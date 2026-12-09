package com.waternet.backend.risk.rules;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.auth.security.SecurityUtils;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.risk.RiskBulkScoringService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * L2 规则配置接口（P1-6）：读配置 / 变更影响预演 / 发布新版本 / 回滚。
 * 发布与回滚后自动重算已存在快照的年度，避免页面仍读旧权重。
 */
@RestController
@RequestMapping("/api/risk/rules")
@RequiredArgsConstructor
public class RiskRuleConfigController {

    private final RiskRuleConfigService rules;
    private final RiskBulkScoringService bulk;
    private final JdbcTemplate jdbc;

    @GetMapping
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> catalogue() {
        return ApiResponse.ok(rules.catalogue());
    }

    @GetMapping("/versions")
    @RequirePermission("api:risk:read")
    public ApiResponse<List<Map<String, Object>>> versions() {
        return ApiResponse.ok(rules.versions());
    }

    @GetMapping("/versions/{id}")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> detail(@PathVariable long id) {
        return ApiResponse.ok(rules.detail(id));
    }

    @PostMapping("/preview")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> preview(
            @RequestBody RiskRuleConfigService.RuleConfigRequest request,
            @RequestParam(required = false) Integer year) {
        return ApiResponse.ok(rules.preview(request, year));
    }

    @PostMapping("/publish")
    @RequirePermission("api:risk:rules")
    public ApiResponse<Map<String, Object>> publish(
            @RequestBody RiskRuleConfigService.RuleConfigRequest request,
            @RequestParam(required = false) Integer year) {
        RiskRuleConfigService.RuleConfigRequest body = request == null
                ? new RiskRuleConfigService.RuleConfigRequest(null, null, null) : request;
        RiskRuleConfig config = rules.publish(body, SecurityUtils.currentUser().getUsername());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("current", config);
        data.put("refresh", refreshSnapshots(year));
        return ApiResponse.ok(data);
    }

    @PostMapping("/versions/{id}/rollback")
    @RequirePermission("api:risk:rules")
    public ApiResponse<Map<String, Object>> rollback(
            @PathVariable long id,
            @RequestParam(required = false) Integer year) {
        RiskRuleConfig config = rules.rollback(id, SecurityUtils.currentUser().getUsername());
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("current", config);
        data.put("refresh", refreshSnapshots(year));
        return ApiResponse.ok(data);
    }

    /**
     * 重算所有已有快照的年度 + 指定年度，保证列表/总览与生效配置一致。
     */
    private Map<String, Object> refreshSnapshots(Integer year) {
        List<Integer> years = jdbc.queryForList(
                "SELECT DISTINCT year FROM risk_snapshot ORDER BY year", Integer.class);
        if (year != null && year > 0 && !years.contains(year)) {
            years.add(year);
        }
        if (years.isEmpty()) {
            years = List.of(year != null && year > 0 ? year : RiskBulkScoringService.currentYear());
        }
        Map<String, Object> result = new LinkedHashMap<>();
        for (Integer target : years) {
            result.put(String.valueOf(target), bulk.refresh(target));
        }
        return result;
    }
}