package com.waternet.backend.order.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.auth.enums.UserRole;
import com.waternet.backend.auth.security.SecurityUtils;
import com.waternet.backend.auth.security.UserPrincipal;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.common.PageResult;
import com.waternet.backend.device.enums.DeviceType;
import com.waternet.backend.entity.DmaZone;
import com.waternet.backend.entity.PipeDevice;
import com.waternet.backend.entity.RepairOrder;
import com.waternet.backend.entity.SysUser;
import com.waternet.backend.mapper.DmaZoneMapper;
import com.waternet.backend.mapper.PipeDeviceMapper;
import com.waternet.backend.mapper.RepairOrderMapper;
import com.waternet.backend.mapper.SysUserMapper;
import com.waternet.backend.order.dto.request.RepairOrderPageQuery;
import com.waternet.backend.order.dto.response.RepairOrderResponse;
import com.waternet.backend.order.dto.response.RepairOrderStatisticsResponse;
import com.waternet.backend.order.enums.OrderStatus;
import com.waternet.backend.order.enums.OrderType;
import com.waternet.backend.zeromq.enums.LeakEventType;
import com.waternet.backend.zeromq.enums.LeakLevel;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 抢修工单查询服务（只读，不含创建逻辑）。
 *
 * <p>创建由 {@link com.waternet.backend.zeromq.service.RepairOrderCreateService} 在
 * 收到 Python {@code AI_ALARM} 消息时自动触发。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RepairOrderQueryService {

    private final RepairOrderMapper repairOrderMapper;
    private final PipeDeviceMapper pipeDeviceMapper;
    private final DmaZoneMapper dmaZoneMapper;
    private final SysUserMapper sysUserMapper;
    private final ObjectMapper objectMapper;

    /**
     * 分页查询工单，支持按设备、状态、漏损等级筛选，按创建时间倒序。
     */
    public PageResult<RepairOrderResponse> page(RepairOrderPageQuery query) {
        validateFilters(query);

        LambdaQueryWrapper<RepairOrder> wrapper = applyDataScope(buildFilterWrapper(query))
                .orderByDesc(RepairOrder::getCreateTime);

        Page<RepairOrder> page = repairOrderMapper.selectPage(
                new Page<>(query.getPage(), query.getSize()), wrapper);

        List<RepairOrderResponse> records = page.getRecords().stream()
                .map(this::toResponse)
                .toList();

        return PageResult.<RepairOrderResponse>builder()
                .records(records)
                .total(page.getTotal())
                .page(page.getCurrent())
                .size(page.getSize())
                .build();
    }

    /** 按工单 ID 查询详情 */
    public RepairOrderResponse getById(UUID orderId) {
        RepairOrder order = loadOrder(orderId);
        assertReadable(order);
        return toResponse(order);
    }

    /**
     * 按设备 ID 查询关联工单列表（联调验证重复预警抑制时使用）。
     * <p>按创建时间倒序，最多返回 50 条。</p>
     */
    public List<RepairOrderResponse> listByDevice(String deviceId) {
        if (!StringUtils.hasText(deviceId)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "设备ID不能为空");
        }

        List<RepairOrder> orders = repairOrderMapper.selectList(applyDataScope(new LambdaQueryWrapper<RepairOrder>()
                .eq(RepairOrder::getDeviceId, deviceId.trim()))
                .orderByDesc(RepairOrder::getCreateTime)
                .last("LIMIT 50"));

        return orders.stream().map(this::toResponse).toList();
    }

    /** 统计各状态工单数量 */
    public RepairOrderStatisticsResponse statistics() {
        long pending = countByStatus(OrderStatus.PENDING.getValue());
        long inProgress = countByStatus(OrderStatus.IN_PROGRESS.getValue());
        long completed = countByStatus(OrderStatus.COMPLETED.getValue());

        return RepairOrderStatisticsResponse.builder()
                .total(pending + inProgress + completed)
                .pending(pending)
                .inProgress(inProgress)
                .completed(completed)
                .build();
    }

    // ── 私有辅助方法 ─────────────────────────────────────────

    private RepairOrder loadOrder(UUID orderId) {
        RepairOrder order = repairOrderMapper.selectById(orderId);
        if (order == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        return order;
    }

    private long countByStatus(short status) {
        Long count = repairOrderMapper.selectCount(applyDataScope(new LambdaQueryWrapper<RepairOrder>()
                .eq(RepairOrder::getOrderStatus, status)));
        return count != null ? count : 0L;
    }

    /**
     * 数据权限：普通用户持有 {@code data:order:own} 时仅可查看指派给自己的工单。
     */
    private LambdaQueryWrapper<RepairOrder> applyDataScope(LambdaQueryWrapper<RepairOrder> wrapper) {
        UserPrincipal principal = SecurityUtils.currentUser();
        if (principal.getRoleId() == UserRole.SUPER_ADMIN.getId()) {
            return wrapper;
        }
        if (principal.hasPermission("data:order:own")) {
            wrapper.eq(RepairOrder::getAssignUserId, principal.getUserId());
        }
        return wrapper;
    }

    private void assertReadable(RepairOrder order) {
        UserPrincipal principal = SecurityUtils.currentUser();
        if (principal.getRoleId() == UserRole.SUPER_ADMIN.getId()) {
            return;
        }
        if (principal.hasPermission("data:order:own")
                && (order.getAssignUserId() == null
                || !order.getAssignUserId().equals(principal.getUserId()))) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权查看该工单");
        }
    }

    private void validateFilters(RepairOrderPageQuery query) {
        if (query.getOrderStatus() != null && !OrderStatus.isValid(query.getOrderStatus())) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }
        if (query.getLeakLevel() != null && !LeakLevel.isValid(query.getLeakLevel())) {
            throw new BusinessException(ErrorCode.ORDER_LEAK_LEVEL_INVALID);
        }
    }

    private LambdaQueryWrapper<RepairOrder> buildFilterWrapper(RepairOrderPageQuery query) {
        LambdaQueryWrapper<RepairOrder> wrapper = new LambdaQueryWrapper<>();
        if (StringUtils.hasText(query.getDeviceId())) {
            wrapper.eq(RepairOrder::getDeviceId, query.getDeviceId().trim());
        }
        if (query.getOrderStatus() != null) {
            wrapper.eq(RepairOrder::getOrderStatus, query.getOrderStatus());
        }
        if (query.getLeakLevel() != null) {
            wrapper.eq(RepairOrder::getLeakLevel, query.getLeakLevel());
        }
        return wrapper;
    }

    private RepairOrderResponse toResponse(RepairOrder order) {
        RepairOrderResponse.RepairOrderResponseBuilder builder = RepairOrderResponse.builder()
                .orderId(order.getOrderId())
                .deviceId(order.getDeviceId())
                .zoneId(order.getZoneId())
                .leakLevel(order.getLeakLevel())
                .leakLevelName(leakLevelLabel(order.getLeakLevel()))
                .leakLocation(order.getLeakLocation())
                .orderStatus(order.getOrderStatus())
                .orderStatusName(OrderStatus.labelOf(order.getOrderStatus()))
                .assignUserId(order.getAssignUserId())
                .createTime(order.getCreateTime())
                .finishTime(order.getFinishTime())
                .eventType(order.getEventType())
                .eventTypeName(LeakEventType.labelOf(order.getEventType()))
                .confidence(order.getConfidence())
                .evidenceType(order.getEvidenceType())
                .modelVersion(order.getModelVersion())
                .candidatePipes(readCandidatePipes(order))
                .pipeNo(order.getPipeNo())
                .pipeNoSource(order.getPipeNoSource())
                .orderType(order.getOrderType())
                .orderTypeName(OrderType.labelOf(order.getOrderType()))
                .actualCause(order.getActualCause())
                .actionTaken(order.getActionTaken())
                .repairCost(order.getRepairCost())
                .downtimeHours(order.getDowntimeHours())
                .outcome(order.getOutcome())
                .adviceKbVersion(order.getAdviceKbVersion())
                .adviceGeneratedAt(order.getAdviceGeneratedAt())
                .adviceSnapshot(readAdviceSnapshot(order));

        enrichDeviceInfo(builder, order);
        enrichAssignUser(builder, order.getAssignUserId());
        return builder.build();
    }

    /** 候选管段以 JSONB 原文存储，解析失败不影响工单本身可读 */
    private List<Map<String, Object>> readCandidatePipes(RepairOrder order) {
        if (!StringUtils.hasText(order.getCandidatePipes())) {
            return List.of();
        }
        try {
            return objectMapper.readValue(order.getCandidatePipes(), new TypeReference<>() {
            });
        } catch (Exception ex) {
            log.warn("工单候选管段解析失败: orderId={}, err={}", order.getOrderId(), ex.getMessage());
            return List.of();
        }
    }

    /** 建议快照以 JSONB 原文存储，解析失败不影响工单本身可读 */
    private Map<String, Object> readAdviceSnapshot(RepairOrder order) {
        if (!StringUtils.hasText(order.getAdviceSnapshot())) {
            return null;
        }
        try {
            return objectMapper.readValue(order.getAdviceSnapshot(), new TypeReference<>() {
            });
        } catch (Exception ex) {
            log.warn("工单建议快照解析失败: orderId={}, err={}", order.getOrderId(), ex.getMessage());
            return null;
        }
    }

    private void enrichAssignUser(RepairOrderResponse.RepairOrderResponseBuilder builder, Integer assignUserId) {
        if (assignUserId == null) {
            return;
        }
        SysUser user = sysUserMapper.selectById(assignUserId);
        if (user != null) {
            builder.assignUserName(user.getUserName());
        }
    }

    private void enrichDeviceInfo(RepairOrderResponse.RepairOrderResponseBuilder builder, RepairOrder order) {
        PipeDevice device = pipeDeviceMapper.selectById(order.getDeviceId());
        Integer zoneId = order.getZoneId();
        if (device != null) {
            builder.deviceType(device.getDeviceType());
            builder.deviceTypeName(deviceTypeLabel(device.getDeviceType()));
            if (zoneId == null) {
                zoneId = device.getZoneId();
            }
        }
        if (zoneId == null) {
            return;
        }
        builder.zoneId(zoneId);
        DmaZone zone = dmaZoneMapper.selectById(zoneId);
        if (zone != null) {
            builder.zoneName(zone.getZoneName());
        }
    }

    private String deviceTypeLabel(Short deviceType) {
        if (!DeviceType.isValid(deviceType)) {
            return null;
        }
        return DeviceType.fromValue(deviceType).getLabel();
    }

    private String leakLevelLabel(Short leakLevel) {
        if (!LeakLevel.isValid(leakLevel)) {
            return null;
        }
        for (LeakLevel level : LeakLevel.values()) {
            if (level.getValue() == leakLevel) {
                return level.getLabel();
            }
        }
        return null;
    }
}
