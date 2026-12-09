package com.waternet.backend.order.service;

import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.entity.RepairOrder;
import com.waternet.backend.mapper.RepairOrderMapper;
import com.waternet.backend.mapper.SysUserMapper;
import com.waternet.backend.order.dto.request.RepairOrderStatusUpdateRequest;
import com.waternet.backend.order.photo.enums.PhotoStage;
import com.waternet.backend.order.photo.service.RepairOrderPhotoService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigDecimal;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 完工闭环字段写入规则：实际原因 / 处置措施必填，成本与停水时长原样落库。
 */
class RepairOrderManageServiceTest {

    private final UUID orderId = UUID.randomUUID();

    private RepairOrderMapper repairOrderMapper;
    private RepairOrderQueryService queryService;
    private RepairOrderPhotoService photoService;
    private RepairOrderCompletionService completionService;
    private RepairOrderManageService manageService;

    @BeforeEach
    void setUp() {
        repairOrderMapper = mock(RepairOrderMapper.class);
        queryService = mock(RepairOrderQueryService.class);
        photoService = mock(RepairOrderPhotoService.class);
        completionService = mock(RepairOrderCompletionService.class);
        manageService = new RepairOrderManageService(
                repairOrderMapper, mock(SysUserMapper.class), queryService, photoService, completionService);
        when(repairOrderMapper.selectById(orderId)).thenReturn(inProgressOrder());
        when(photoService.hasValidStage(eq(orderId), any(PhotoStage.class))).thenReturn(true);
    }

    @Test
    void completeOrderWritesClosingInfo() {
        RepairOrderStatusUpdateRequest request = new RepairOrderStatusUpdateRequest();
        request.setOrderStatus((short) 2);
        request.setActualCause("  DN200 铸铁管接口锈蚀渗漏 ");
        request.setActionTaken("更换管段 3 米并打卡箍");
        request.setOutcome(" 已修复 ");
        request.setRepairCost(new BigDecimal("1200.50"));
        request.setDowntimeHours(new BigDecimal("2.5"));

        manageService.updateStatus(orderId, request);

        ArgumentCaptor<RepairOrder> captor = ArgumentCaptor.forClass(RepairOrder.class);
        verify(repairOrderMapper).updateById(captor.capture());
        RepairOrder saved = captor.getValue();
        assertEquals((short) 2, saved.getOrderStatus());
        assertNotNull(saved.getFinishTime());
        assertEquals("DN200 铸铁管接口锈蚀渗漏", saved.getActualCause());
        assertEquals("更换管段 3 米并打卡箍", saved.getActionTaken());
        assertEquals("已修复", saved.getOutcome());
        assertEquals(new BigDecimal("1200.50"), saved.getRepairCost());
        assertEquals(new BigDecimal("2.5"), saved.getDowntimeHours());
        verify(completionService).onCompleted(saved);
    }

    @Test
    void completeOrderRequiresActualCauseAndActionTaken() {
        RepairOrderStatusUpdateRequest request = new RepairOrderStatusUpdateRequest();
        request.setOrderStatus((short) 2);
        request.setActualCause(" ");
        request.setActionTaken("更换管段");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> manageService.updateStatus(orderId, request));

        assertEquals(ErrorCode.BAD_REQUEST, ex.getErrorCode());
        verify(repairOrderMapper, never()).updateById(any(RepairOrder.class));
        verify(queryService, never()).getById(any());
    }

    @Test
    void completeOrderStillBlockedWithoutPhotoEvidence() {
        when(photoService.hasValidStage(eq(orderId), any(PhotoStage.class))).thenReturn(false);
        RepairOrderStatusUpdateRequest request = new RepairOrderStatusUpdateRequest();
        request.setOrderStatus((short) 2);
        request.setActualCause("接口锈蚀");
        request.setActionTaken("打卡箍");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> manageService.updateStatus(orderId, request));

        assertEquals(ErrorCode.PHOTO_REQUIRED, ex.getErrorCode());
        verify(repairOrderMapper, never()).updateById(any(RepairOrder.class));
    }

    private RepairOrder inProgressOrder() {
        RepairOrder order = new RepairOrder();
        order.setOrderId(orderId);
        order.setOrderStatus((short) 1);
        order.setAssignUserId(1);
        order.setPipeNo("P-0001");
        order.setOrderType("emergency");
        order.setIsDelete(false);
        return order;
    }
}