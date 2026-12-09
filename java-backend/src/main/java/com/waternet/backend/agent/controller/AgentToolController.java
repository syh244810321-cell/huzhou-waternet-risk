package com.waternet.backend.agent.controller;

import com.waternet.backend.agent.service.AgentToolService;
import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 智能问答只读工具接口。
 *
 * <p>仅由 Python 智能体携带用户令牌调用；不对外暴露写操作，
 * 所有返回都经过裁剪（时间窗、条数、字段白名单）。</p>
 */
@RestController
@RequestMapping("/api/agent/tools")
@RequiredArgsConstructor
public class AgentToolController {

    private final AgentToolService toolService;
    private final com.waternet.backend.risk.product.RiskProductService product;
    @GetMapping("/decision") @RequirePermission("api:risk:read")
    public ApiResponse<Map<String,Object>> decision(@RequestParam String pipeNo,@RequestParam(defaultValue="2024") int year){
      if(!com.waternet.backend.auth.security.SecurityUtils.currentUser().hasPermission("api:agent:chat"))throw new com.waternet.backend.common.BusinessException(com.waternet.backend.common.ErrorCode.FORBIDDEN);
      return ApiResponse.ok(product.decision(pipeNo,year,false));
    }
    @GetMapping("/decision-plan") @RequirePermission("api:risk:read")
    public ApiResponse<Map<String,Object>> decisionPlan(@RequestParam(defaultValue="2024") int year,@RequestParam(defaultValue="5") int quota){
      if(!com.waternet.backend.auth.security.SecurityUtils.currentUser().hasPermission("api:agent:chat"))throw new com.waternet.backend.common.BusinessException(com.waternet.backend.common.ErrorCode.FORBIDDEN);
      return ApiResponse.ok(product.inspectionPlan(new com.waternet.backend.risk.product.RiskProductService.Scope(year,300,"","",null,null,"","","prob"),quota));
    }

    @GetMapping("/alarm")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> alarm(
            @RequestParam(required = false) String alarmId,
            @RequestParam(required = false) String orderId,
            @RequestParam(required = false) String deviceId,
            @RequestParam(defaultValue = "3") int limit) {
        return ApiResponse.ok(toolService.getAlarm(alarmId, orderId, deviceId, limit));
    }

    @GetMapping("/trend")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> trend(
            @RequestParam String deviceId,
            @RequestParam(defaultValue = "flow") String metric,
            @RequestParam(defaultValue = "360") int minutes) {
        return ApiResponse.ok(toolService.getTrend(deviceId, metric, minutes));
    }

    @GetMapping("/pipe")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> pipe(@RequestParam String pipeNo) {
        return ApiResponse.ok(toolService.getPipe(pipeNo));
    }

    @GetMapping("/pipes")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> pipes(
            @RequestParam(required = false) String road,
            @RequestParam(required = false) String material,
            @RequestParam(required = false) String materialEnum,
            @RequestParam(required = false) List<String> riskLevel,
            @RequestParam(required = false) Integer ageMin,
            @RequestParam(required = false) Integer ageMax,
            @RequestParam(required = false) Integer diameterMin,
            @RequestParam(required = false) Integer diameterMax,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "10") int limit) {
        return ApiResponse.ok(toolService.searchPipes(
                road, material, materialEnum, riskLevel,
                ageMin, ageMax, diameterMin, diameterMax, sort, limit));
    }

    @GetMapping("/pipes/aggregate")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> aggregatePipes(
            @RequestParam(required = false) String road,
            @RequestParam(required = false) String material,
            @RequestParam(required = false) String materialEnum,
            @RequestParam(required = false) List<String> riskLevel,
            @RequestParam(required = false) Integer ageMin,
            @RequestParam(required = false) Integer ageMax,
            @RequestParam(required = false) Integer diameterMin,
            @RequestParam(required = false) Integer diameterMax,
            @RequestParam(defaultValue = "risk_level") String groupBy,
            @RequestParam(defaultValue = "10") int topN) {
        return ApiResponse.ok(toolService.aggregatePipes(
                road, material, materialEnum, riskLevel,
                ageMin, ageMax, diameterMin, diameterMax, groupBy, topN));
    }

    @GetMapping("/pipe-neighbors-v2")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> pipeNeighborsV2(@RequestParam String pipeNo) {
        return ApiResponse.ok(toolService.getPipeNeighborsV2(pipeNo));
    }

    @GetMapping("/topology/stats")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> topologyStats() {
        return ApiResponse.ok(toolService.getTopologyStats());
    }

    @GetMapping("/repair-orders")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> repairOrders(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) Integer month,
            @RequestParam(required = false) Integer leakLevel,
            @RequestParam(required = false) String road) {
        return ApiResponse.ok(toolService.queryRepairOrders(keyword, month, leakLevel, road));
    }

    @GetMapping("/repair-orders/stats")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> repairOrderStats(
            @RequestParam(defaultValue = "month") String groupBy,
            @RequestParam(required = false) Integer month,
            @RequestParam(required = false) Integer leakLevel,
            @RequestParam(required = false) String road,
            @RequestParam(defaultValue = "10") int topN) {
        return ApiResponse.ok(toolService.getRepairOrderStats(groupBy, topN, month, leakLevel, road));
    }

    @GetMapping("/pipe-neighbors")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> pipeNeighbors(@RequestParam String pipeNo) {
        return ApiResponse.ok(toolService.getPipeNeighbors(pipeNo));
    }

    @GetMapping("/dashboard")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> dashboard() {
        return ApiResponse.ok(toolService.getDashboard());
    }

    @GetMapping("/kb-rules")
    @RequirePermission("api:agent:chat")
    public ApiResponse<List<Map<String, Object>>> kbRules(
            @RequestParam(required = false) String material,
            @RequestParam(required = false) Integer age) {
        return ApiResponse.ok(toolService.getKbRules(material, age));
    }
}