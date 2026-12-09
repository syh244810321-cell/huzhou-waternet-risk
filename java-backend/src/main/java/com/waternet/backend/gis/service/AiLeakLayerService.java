package com.waternet.backend.gis.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.entity.RepairOrder;
import com.waternet.backend.gis.dto.AiLeakPipeDto;
import com.waternet.backend.mapper.RepairOrderMapper;
import com.waternet.backend.order.enums.OrderStatus;
import com.waternet.backend.zeromq.enums.LeakEventType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 从未结抢修工单还原 AI 疑似漏损管段图层。
 *
 * <p>为什么以工单为数据源，而不是内存里的最新告警：一张图上高亮的必须是值班人员
 * 手上真实存在的任务。工单关掉，管段就不再高亮；服务重启也不会让地图失忆。
 * 若取内存快照，重启后图层清空而库里工单还在，两边就对不上了。</p>
 *
 * <p><b>为什么还要加时间窗口</b>（{@code waternet.ai-leak.window-minutes}）：
 * 下面的去重规则 {@link #preferMoreCertain} 是"先比工单置信度、再比得分"，
 * 而置信度高的往往是**更早**的工单 —— 于是图层会被历史工单长期霸占：
 * 实测图上那条 {@code AI 疑似 P-8 · 86%} 的置信度与 rank 实际来自**前天**的工单，
 * 而当天刚发生的告警（置信度 0.83）被它压下去。展示出来的既不是"当前状态"，
 * 也不随新告警更新。加窗口后只统计最近的工单，置信度与 rank 才反映当下。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AiLeakLayerService {

    /** 单张图最多读多少个未结工单，避免历史积压把前端拖死 */
    private static final int MAX_ORDERS = 50;

    /**
     * 只统计最近多少分钟内创建的未结工单。
     *
     * <p>≤ 0 表示不限制（退回到"所有未结工单"，即加窗口之前的行为）。
     * 调大 → 图上保留更久的历史告警；调小 → 只显示最近几次告警。</p>
     */
    @Value("${waternet.ai-leak.window-minutes:120}")
    private long windowMinutes;

    private final RepairOrderMapper repairOrderMapper;
    private final ObjectMapper objectMapper;

    /**
     * @return 按置信度、相对得分降序的候选管段；同一管段被多张工单命中时只留最可能的那条
     */
    public List<AiLeakPipeDto> fromOpenOrders() {
        LambdaQueryWrapper<RepairOrder> query = new LambdaQueryWrapper<RepairOrder>()
                .in(RepairOrder::getOrderStatus,
                        OrderStatus.PENDING.getValue(), OrderStatus.IN_PROGRESS.getValue())
                .isNotNull(RepairOrder::getCandidatePipes);
        if (windowMinutes > 0) {
            // 注意顺序：MyBatis-Plus 的 last() 会把片段拼到 SQL 最末尾，
            // 所以时间条件必须在 last("LIMIT …") 之前加进去。
            query.ge(RepairOrder::getCreateTime, LocalDateTime.now().minusMinutes(windowMinutes));
        }
        query.orderByDesc(RepairOrder::getCreateTime).last("LIMIT " + MAX_ORDERS);
        List<RepairOrder> orders = repairOrderMapper.selectList(query);

        Map<String, AiLeakPipeDto> bestByPipe = new LinkedHashMap<>();
        for (RepairOrder order : orders) {
            for (AiLeakPipeDto candidate : toCandidates(order)) {
                bestByPipe.merge(candidate.getPipeNo(), candidate, this::preferMoreCertain);
            }
        }

        List<AiLeakPipeDto> result = new ArrayList<>(bestByPipe.values());
        result.sort(Comparator
                .comparing((AiLeakPipeDto dto) ->
                        dto.getConfidence() != null ? dto.getConfidence() : BigDecimal.ZERO)
                .reversed()
                .thenComparing(Comparator.comparingDouble(AiLeakPipeDto::getScore).reversed()));
        if (log.isDebugEnabled()) {
            log.debug("AI 疑似图层: 窗口 {} min，命中 {} 张未结工单 → {} 条候选管段",
                    windowMinutes > 0 ? windowMinutes + "分钟" : "不限",
                    orders.size(), result.size());
        }
        return result;
    }

    private List<AiLeakPipeDto> toCandidates(RepairOrder order) {
        List<Map<String, Object>> pipes = readCandidatePipes(order);
        String eventTypeName = LeakEventType.labelOf(order.getEventType());
        List<AiLeakPipeDto> candidates = new ArrayList<>(pipes.size());
        for (int index = 0; index < pipes.size(); index++) {
            Map<String, Object> item = pipes.get(index);
            String pipeNo = asText(item.get("pipeId"));
            if (pipeNo == null) {
                continue;
            }
            candidates.add(AiLeakPipeDto.builder()
                    .pipeNo(pipeNo)
                    .orderId(order.getOrderId() != null ? order.getOrderId().toString() : null)
                    .zoneId(order.getZoneId())
                    .score(asScore(item.get("score")))
                    .confidence(order.getConfidence())
                    .eventType(order.getEventType())
                    .eventTypeName(eventTypeName)
                    .leakLevel(order.getLeakLevel())
                    .evidence(asText(item.get("evidence")))
                    .fromNode(asText(item.get("fromNode")))
                    .toNode(asText(item.get("toNode")))
                    .rank(index + 1)
                    .detectedAt(order.getCreateTime())
                    .build());
        }
        return candidates;
    }

    private List<Map<String, Object>> readCandidatePipes(RepairOrder order) {
        try {
            List<Map<String, Object>> pipes = objectMapper.readValue(
                    order.getCandidatePipes(), new TypeReference<>() {
                    });
            return pipes != null ? pipes : List.of();
        } catch (Exception ex) {
            log.warn("工单候选管段解析失败，跳过该工单: orderId={}, err={}",
                    order.getOrderId(), ex.getMessage());
            return List.of();
        }
    }

    /**
     * 同一管段被多张工单命中时，先比工单置信度，再比该管段的相对得分。
     */
    private AiLeakPipeDto preferMoreCertain(AiLeakPipeDto existing, AiLeakPipeDto incoming) {
        BigDecimal existingConfidence = existing.getConfidence();
        BigDecimal incomingConfidence = incoming.getConfidence();
        if (existingConfidence == null || incomingConfidence == null) {
            return existingConfidence == null && incomingConfidence != null ? incoming : existing;
        }
        int byConfidence = existingConfidence.compareTo(incomingConfidence);
        if (byConfidence != 0) {
            return byConfidence >= 0 ? existing : incoming;
        }
        return existing.getScore() >= incoming.getScore() ? existing : incoming;
    }

    private String asText(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private Double asScore(Object value) {
        if (value instanceof Number number) {
            return Math.max(0.0, Math.min(1.0, number.doubleValue()));
        }
        return 0.0;
    }
}
