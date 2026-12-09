package com.waternet.backend.order.service;

import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.entity.RepairOrder;
import com.waternet.backend.entity.SysUser;
import com.waternet.backend.mapper.RepairOrderMapper;
import com.waternet.backend.mapper.SysUserMapper;
import com.waternet.backend.order.dto.request.RepairOrderAssignRequest;
import com.waternet.backend.order.dto.request.RepairOrderStatusUpdateRequest;
import com.waternet.backend.order.dto.response.RepairOrderResponse;
import com.waternet.backend.order.enums.OrderStatus;
import com.waternet.backend.order.photo.enums.PhotoStage;
import com.waternet.backend.order.photo.service.RepairOrderPhotoService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 抢修工单写操作：指派处理人、更新状态。
 *
 * <p>创建由 {@link com.waternet.backend.zeromq.service.RepairOrderCreateService} 负责。</p>
 */
@Service
@RequiredArgsConstructor
public class RepairOrderManageService {

    private final RepairOrderMapper repairOrderMapper;
    private final SysUserMapper sysUserMapper;
    private final RepairOrderQueryService queryService;
    private final RepairOrderPhotoService photoService;
    private final RepairOrderCompletionService completionService;

    @Transactional
    public RepairOrderResponse assign(UUID orderId, RepairOrderAssignRequest request) {
        RepairOrder order = loadOrder(orderId);
        SysUser assignee = loadActiveUser(request.getAssignUserId());

        order.setAssignUserId(assignee.getUserId());
        if (order.getOrderStatus() == OrderStatus.PENDING.getValue()) {
            order.setOrderStatus(OrderStatus.IN_PROGRESS.getValue());
        }
        repairOrderMapper.updateById(order);
        return queryService.getById(orderId);
    }

    @Transactional
    public RepairOrderResponse updateStatus(UUID orderId, RepairOrderStatusUpdateRequest request) {
        if (!OrderStatus.isValid(request.getOrderStatus())) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_INVALID);
        }

        RepairOrder order = loadOrder(orderId);
        short current = order.getOrderStatus();
        short target = request.getOrderStatus();

        if (current == target) {
            return queryService.getById(orderId);
        }
        if (!isAllowedTransition(current, target)) {
            throw new BusinessException(ErrorCode.ORDER_STATUS_TRANSITION_INVALID);
        }

        order.setOrderStatus(target);
        if (target == OrderStatus.COMPLETED.getValue()) {
            if (!photoService.hasValidStage(orderId, PhotoStage.BEFORE)
                    || !photoService.hasValidStage(orderId, PhotoStage.AFTER)) {
                throw new BusinessException(ErrorCode.PHOTO_REQUIRED);
            }
            applyClosingInfo(order, request);
            order.setFinishTime(LocalDateTime.now());
        } else if (target == OrderStatus.IN_PROGRESS.getValue() && order.getAssignUserId() == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_ASSIGNED);
        }
        repairOrderMapper.updateById(order);
        if (target == OrderStatus.COMPLETED.getValue()) {
            completionService.onCompleted(order);
        }
        return queryService.getById(orderId);
    }

    /**
     * 完工闭环：实际原因与处置措施必填，成本 / 停水时长 / 结论可为空。
     * <p>这些字段只在完工这一次写入，用于后续复发归因与成本统计。</p>
     */
    private void applyClosingInfo(RepairOrder order, RepairOrderStatusUpdateRequest request) {
        String actualCause = trimToNull(request.getActualCause());
        String actionTaken = trimToNull(request.getActionTaken());
        if (actualCause == null || actionTaken == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "完工需填写实际原因和处置措施");
        }
        order.setActualCause(actualCause);
        order.setActionTaken(actionTaken);
        order.setOutcome(trimToNull(request.getOutcome()));
        order.setRepairCost(request.getRepairCost());
        order.setDowntimeHours(request.getDowntimeHours());
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private RepairOrder loadOrder(UUID orderId) {
        RepairOrder order = repairOrderMapper.selectById(orderId);
        if (order == null) {
            throw new BusinessException(ErrorCode.ORDER_NOT_FOUND);
        }
        return order;
    }

    private SysUser loadActiveUser(Integer userId) {
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null || Boolean.TRUE.equals(user.getIsDelete())) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "指派用户不存在");
        }
        if (!Boolean.TRUE.equals(user.getUserStatus())) {
            throw new BusinessException(ErrorCode.USER_DISABLED, "指派用户已禁用");
        }
        return user;
    }

    private boolean isAllowedTransition(short current, short target) {
        if (current == OrderStatus.PENDING.getValue()) {
            return target == OrderStatus.IN_PROGRESS.getValue();
        }
        if (current == OrderStatus.IN_PROGRESS.getValue()) {
            return target == OrderStatus.COMPLETED.getValue();
        }
        return false;
    }
}
