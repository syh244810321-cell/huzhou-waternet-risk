package com.waternet.backend.zeromq.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.entity.RepairOrder;
import com.waternet.backend.mapper.RepairOrderMapper;
import com.waternet.backend.risk.RiskAnalysisService;
import com.waternet.backend.zeromq.config.ZeroMqProperties;
import com.waternet.backend.zeromq.dto.message.AiAlarmMessage;
import com.waternet.backend.zeromq.enums.LeakEventType;
import com.waternet.backend.zeromq.enums.LeakLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * AI 预警驱动的抢修工单创建服务。
 *
 * <p>Java 业务层写入 {@code repair_order} 表，符合跨语言权限：
 * 时序表由 IoT 模块写入，工单由 Java 写入。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RepairOrderCreateService {

    /** 工单状态：待处理 */
    private static final short ORDER_STATUS_PENDING = 0;

    /** 工单状态：处理中 */
    private static final short ORDER_STATUS_IN_PROGRESS = 1;

    /** NUMERIC(5,4) 能容纳的最大值 */
    private static final BigDecimal CONFIDENCE_MAX = BigDecimal.ONE;

    /** pipe_no 来源：告警候选管段 */
    private static final String PIPE_NO_SOURCE_ALARM = "alarm_candidate";

    private final RepairOrderMapper repairOrderMapper;
    private final ZeroMqProperties properties;
    private final ObjectMapper objectMapper;
    private final RiskAnalysisService riskAnalysisService;

    /**
     * 根据 Python 预警消息创建抢修工单。
     *
     * @return {@code true} 成功新建；{@code false} 因重复抑制跳过
     */
    @Transactional
    public boolean createFromAiAlarm(AiAlarmMessage message) {
        if (isDuplicateAlarm(message)) {
            log.info("该分区短时间重复预警，跳过工单创建: zoneId={}, deviceId={}",
                    message.getZoneId(), message.getDeviceId());
            return false;
        }

        RepairOrder order = new RepairOrder();
        order.setOrderId(UUID.randomUUID());
        order.setDeviceId(message.getDeviceId().trim());
        order.setLeakLevel(message.getLeakLevel());
        order.setLeakLocation(StringUtils.hasText(message.getLeakLocation())
                ? message.getLeakLocation().trim()
                : buildDefaultLocation(message));
        order.setOrderStatus(ORDER_STATUS_PENDING);
        order.setAssignUserId(null);
        order.setCreateTime(message.getAlarmTime() != null ? message.getAlarmTime() : LocalDateTime.now());
        order.setFinishTime(null);
        order.setZoneId(message.getZoneId());
        order.setEventType(LeakEventType.normalizeCode(message.getEventType()));
        order.setConfidence(normalizeConfidence(message.getConfidence()));
        order.setEvidenceType(trimToNull(message.getEvidenceType()));
        order.setModelVersion(trimToNull(message.getModelVersion()));
        order.setCandidatePipes(writeCandidatePipes(message));
        order.setPipeNo(extractPipeNo(message));
        order.setPipeNoSource(order.getPipeNo() == null ? null : PIPE_NO_SOURCE_ALARM);
        order.setIsDelete(false);
        // P1-9：建议快照与工单同事务落库，保证事后可追溯当时的规则与动作
        riskAnalysisService.applyAdviceSnapshot(order);

        try {
            repairOrderMapper.insert(order);
            log.info("AI 预警工单已创建: orderId={}, zoneId={}, deviceId={}, leakLevel={}, eventType={}",
                    order.getOrderId(), order.getZoneId(), order.getDeviceId(),
                    order.getLeakLevel(), order.getEventType());
            return true;
        } catch (Exception ex) {
            log.error("预警工单数据库写入失败: deviceId={}", message.getDeviceId(), ex);
            return false;
        }
    }

    /**
     * 同一分区在配置窗口内已有待处理/处理中工单则视为重复预警。
     *
     * <p>按分区而不是按设备判定：算法本身以 DMA 为研判单位，一次漏损会在同一个分区的
     * 几个窗口里连续命中，若按设备去重，代表设备漂移一次就会重复开出一张工单。</p>
     */
    private boolean isDuplicateAlarm(AiAlarmMessage message) {
        LocalDateTime since = LocalDateTime.now()
                .minusMinutes(properties.getAlarm().getDuplicateWindowMinutes());

        LambdaQueryWrapper<RepairOrder> wrapper = new LambdaQueryWrapper<RepairOrder>()
                .in(RepairOrder::getOrderStatus, ORDER_STATUS_PENDING, ORDER_STATUS_IN_PROGRESS)
                .ge(RepairOrder::getCreateTime, since);
        if (message.getZoneId() != null) {
            wrapper.eq(RepairOrder::getZoneId, message.getZoneId());
        } else {
            wrapper.eq(RepairOrder::getDeviceId, message.getDeviceId().trim());
        }
        Long count = repairOrderMapper.selectCount(wrapper);
        return count != null && count > 0;
    }

    /**
     * 从候选管段 Top-1 提取管段业务主键。
     *
     * <p>算法侧字段名为 {@code pipeId}（与 pipe_topology.pipe_no 对齐），
     * 兼容旧消息里的 {@code pipeNo}；都没有则不写 pipe_no。</p>
     */
    private String extractPipeNo(AiAlarmMessage message) {
        if (message.getCandidatePipes() == null || message.getCandidatePipes().isEmpty()) {
            return null;
        }
        Map<String, Object> top = message.getCandidatePipes().get(0);
        if (top == null) {
            return null;
        }
        Object pipeNo = top.get("pipeId");
        if (pipeNo == null) {
            pipeNo = top.get("pipeNo");
        }
        if (pipeNo == null) {
            return null;
        }
        String value = String.valueOf(pipeNo).trim();
        return StringUtils.hasText(value) ? value : null;
    }

    private String writeCandidatePipes(AiAlarmMessage message) {
        if (message.getCandidatePipes() == null || message.getCandidatePipes().isEmpty()) {
            return null;
        }
        try {
            return objectMapper.writeValueAsString(message.getCandidatePipes());
        } catch (Exception ex) {
            log.warn("候选管段序列化失败，工单仍会创建但不含定位结果: deviceId={}",
                    message.getDeviceId(), ex);
            return null;
        }
    }

    private BigDecimal normalizeConfidence(BigDecimal confidence) {
        if (confidence == null) {
            return null;
        }
        if (confidence.signum() < 0) {
            return BigDecimal.ZERO;
        }
        return confidence.min(CONFIDENCE_MAX);
    }

    private String trimToNull(String value) {
        return StringUtils.hasText(value) ? value.trim() : null;
    }

    private String buildDefaultLocation(AiAlarmMessage message) {
        String levelLabel = LeakLevel.isValid(message.getLeakLevel())
                ? "等级" + message.getLeakLevel()
                : "未知等级";
        return "DMA分区" + message.getZoneId() + " " + levelLabel + "漏损预警";
    }
}
