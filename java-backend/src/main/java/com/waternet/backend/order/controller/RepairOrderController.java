package com.waternet.backend.order.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.common.PageResult;
import com.waternet.backend.order.dto.request.RepairOrderAssignRequest;
import com.waternet.backend.order.dto.request.RepairOrderPageQuery;
import com.waternet.backend.order.dto.request.RepairOrderStatusUpdateRequest;
import com.waternet.backend.order.dto.response.RepairOrderResponse;
import com.waternet.backend.order.dto.response.RepairOrderStatisticsResponse;
import com.waternet.backend.order.service.HistoryRepairOrderBackfillService;
import com.waternet.backend.order.service.RepairOrderManageService;
import com.waternet.backend.order.service.RepairOrderQueryService;
import com.waternet.backend.risk.RiskAnalysisService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 抢修工单查询 REST 接口（联调与前端工单页基础能力）。
 *
 * <h2>接口清单</h2>
 * <pre>
 * GET    /api/order/page                       分页 + 条件筛选
 * GET    /api/order/statistics                 各状态数量统计
 * GET    /api/order/device/{deviceId}          按设备查工单（验证重复预警抑制）
 * GET    /api/order/{orderId}                  工单详情
 * GET    /api/order/{orderId}/advice           维修建议（基于候选管段评分的多因素决策建议）
 * PUT    /api/order/{orderId}/assign           指派处理人
 * PUT    /api/order/{orderId}/status           更新工单状态
 * POST   /api/order/admin/backfill-history    从 risk_burst_event 回填 2024 历史工单
 * DELETE /api/order/admin/backfill-history    回滚历史工单（仅清掉历史回填产生的记录）
 * </pre>
 */
@RestController
@RequestMapping("/api/order")
@RequiredArgsConstructor
public class RepairOrderController {

    private final RepairOrderQueryService repairOrderQueryService;
    private final RepairOrderManageService repairOrderManageService;
    private final RiskAnalysisService riskAnalysisService;
    private final HistoryRepairOrderBackfillService backfillService;

    /** 分页查询工单，支持 deviceId / orderStatus / leakLevel 组合筛选 */
    @GetMapping("/page")
    @RequirePermission("api:order:page")
    public ApiResponse<PageResult<RepairOrderResponse>> page(@Valid RepairOrderPageQuery query) {
        return ApiResponse.ok(repairOrderQueryService.page(query));
    }

    /** 各状态工单数量统计 */
    @GetMapping("/statistics")
    @RequirePermission("api:order:statistics")
    public ApiResponse<RepairOrderStatisticsResponse> statistics() {
        return ApiResponse.ok(repairOrderQueryService.statistics());
    }

    /**
     * 按设备 ID 查询关联工单（最近 50 条，创建时间倒序）。
     * <p>静态路径须置于 {@code /{orderId}} 之前。</p>
     */
    @GetMapping("/device/{deviceId}")
    @RequirePermission("api:order:device-list")
    public ApiResponse<List<RepairOrderResponse>> listByDevice(@PathVariable String deviceId) {
        return ApiResponse.ok(repairOrderQueryService.listByDevice(deviceId));
    }

    /** 按工单 ID 查询详情 */
    @GetMapping("/{orderId}")
    @RequirePermission("api:order:view")
    public ApiResponse<RepairOrderResponse> get(@PathVariable UUID orderId) {
        return ApiResponse.ok(repairOrderQueryService.getById(orderId));
    }

    /**
     * 维修建议：基于候选管段第一段（P1）的四维评分，生成多因素机理 + 动作建议。
     *
     * <p>返回值参见 {@link RiskAnalysisService#adviceForOrder}：
     * <ul>
     *   <li>{@code level} 风险等级（高/较高/中/低）</li>
     *   <li>{@code priority} P0~P3 处置优先级</li>
     *   <li>{@code action} 建议动作（派单/计划/巡检）</li>
     *   <li>{@code review} 复查建议</li>
     *   <li>{@code mechanism} 风险机理（按维度）</li>
     *   <li>{@code actions} 具体动作清单</li>
     *   <li>{@code triggers} 多因素组合风险</li>
     *   <li>{@code summary} 一句话总结</li>
     *   <li>{@code riskPoints} 超过满分 60% 的高贡献子项</li>
     *   <li>{@code totalScore} 候选管段当前综合分</li>
     *   <li>{@code available} 是否拿到了真实评分数据</li>
     * </ul>
     */
    @GetMapping("/{orderId}/advice")
    @RequirePermission("api:order:view")
    public ApiResponse<Map<String, Object>> advice(@PathVariable UUID orderId) {
        RepairOrderResponse order = repairOrderQueryService.getById(orderId);
        String candidatePipeNo = null;
        if (order.getCandidatePipes() != null && !order.getCandidatePipes().isEmpty()) {
            Object pipeId = order.getCandidatePipes().get(0).get("pipeId");
            if (pipeId != null) {
                candidatePipeNo = String.valueOf(pipeId);
            }
        }
        return ApiResponse.ok(riskAnalysisService.adviceForOrder(orderId, candidatePipeNo));
    }

    /** 指派抢修处理人（待处理工单将自动转为处理中） */
    @PutMapping("/{orderId}/assign")
    @RequirePermission("api:order:assign")
    public ApiResponse<RepairOrderResponse> assign(@PathVariable UUID orderId,
                                                   @Valid @RequestBody RepairOrderAssignRequest request) {
        return ApiResponse.ok(repairOrderManageService.assign(orderId, request));
    }

    /** 更新工单状态（待处理→处理中→已完成） */
    @PutMapping("/{orderId}/status")
    @RequirePermission("api:order:update-status")
    public ApiResponse<RepairOrderResponse> updateStatus(@PathVariable UUID orderId,
                                                         @Valid @RequestBody RepairOrderStatusUpdateRequest request) {
        return ApiResponse.ok(repairOrderManageService.updateStatus(orderId, request));
    }

    /**
     * 一键导入 2024 历史工单：把 {@code risk_burst_event} 表的每条爆管回填为
     * {@code repair_order} 中的一张"已完成"工单，供前端演示用。
     *
     * <p>{@code dryRun=true} 仅统计将插入多少条，不写入；
     * 默认 {@code dryRun=false}，幂等可重跑。</p>
     */
    @PostMapping("/admin/backfill-history")
    @RequirePermission("api:order:admin")
    public ApiResponse<Map<String, Object>> backfillHistory(
            @RequestParam(defaultValue = "false") boolean dryRun) {
        return ApiResponse.ok(backfillService.backfill(dryRun));
    }

    /** 回滚历史工单（仅清掉 model_version = history-backfill-2024 的记录，不动实时工单）。 */
    @DeleteMapping("/admin/backfill-history")
    @RequirePermission("api:order:admin")
    public ApiResponse<Map<String, Object>> rollbackBackfill() {
        return ApiResponse.ok(backfillService.rollback());
    }
}
