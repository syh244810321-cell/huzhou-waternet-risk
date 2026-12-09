package com.waternet.backend.risk.kb;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import lombok.RequiredArgsConstructor;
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

/**
 * 风险知识库接口（P1-7）：规则与标准来源的读、写、发布、停用。
 * 读复用 api:risk:read，写使用 api:risk:kb。
 */
@RestController
@RequestMapping("/api/risk/kb")
@RequiredArgsConstructor
public class KbRuleController {

    private final KbRuleService kb;

    @GetMapping("/catalogue")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> catalogue() {
        return ApiResponse.ok(kb.catalogue());
    }

    @GetMapping("/rules")
    @RequirePermission("api:risk:read")
    public ApiResponse<List<Map<String, Object>>> rules(
            @RequestParam(required = false) String material,
            @RequestParam(required = false) String status) {
        return ApiResponse.ok(kb.listRules(material, status).stream().map(KbRule::toMap).toList());
    }

    @PostMapping("/rules")
    @RequirePermission("api:risk:kb")
    public ApiResponse<Map<String, Object>> create(@RequestBody KbRuleService.KbRuleRequest request) {
        return ApiResponse.ok(kb.createRule(request).toMap());
    }

    @PutMapping("/rules/{ruleId}")
    @RequirePermission("api:risk:kb")
    public ApiResponse<Map<String, Object>> update(@PathVariable String ruleId,
                                                   @RequestBody KbRuleService.KbRuleRequest request) {
        return ApiResponse.ok(kb.updateRule(ruleId, request).toMap());
    }

    @PostMapping("/rules/{ruleId}/publish")
    @RequirePermission("api:risk:kb")
    public ApiResponse<Map<String, Object>> publish(@PathVariable String ruleId) {
        return ApiResponse.ok(kb.publish(ruleId).toMap());
    }

    @PostMapping("/rules/{ruleId}/disable")
    @RequirePermission("api:risk:kb")
    public ApiResponse<Map<String, Object>> disable(@PathVariable String ruleId) {
        return ApiResponse.ok(kb.disable(ruleId).toMap());
    }

    @GetMapping("/sources")
    @RequirePermission("api:risk:read")
    public ApiResponse<List<Map<String, Object>>> sources() {
        return ApiResponse.ok(kb.listSources());
    }

    @PostMapping("/sources")
    @RequirePermission("api:risk:kb")
    public ApiResponse<Map<String, Object>> createSource(@RequestBody KbRuleService.KbSourceRequest request) {
        return ApiResponse.ok(kb.createSource(request));
    }

    @PutMapping("/sources/{sourceId}")
    @RequirePermission("api:risk:kb")
    public ApiResponse<Map<String, Object>> updateSource(@PathVariable String sourceId,
                                                         @RequestBody KbRuleService.KbSourceRequest request) {
        return ApiResponse.ok(kb.updateSource(sourceId, request));
    }
}