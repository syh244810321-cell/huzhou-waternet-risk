package com.waternet.backend.pipes;

import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.common.PageResult;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管道基本信息表 API。
 *
 *   GET /api/pipes/properties/columns        列定义（前端 tab + 列设置）
 *   GET /api/pipes/properties/filters        多维筛选项
 *   GET /api/pipes/properties/page           分页查询（keyword + filters + page + size）
 *
 * 数据源：PipePropertiesService 启动时载入 classpath:data/DemoPipes属性数据.xlsx。
 */
@RestController
@RequestMapping("/api/pipes/properties")
@RequiredArgsConstructor
public class PipePropertiesController {

    private final PipePropertiesService service;

    @GetMapping("/columns")
    public ApiResponse<PipePropertiesColumns> columns() {
        return ApiResponse.ok(service.getColumns());
    }

    @GetMapping("/filters")
    public ApiResponse<PipePropertiesFilters> filters() {
        return ApiResponse.ok(service.getFilters());
    }

    @GetMapping("/page")
    public ApiResponse<PageResult<PipePropertiesRow>> page(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) List<String> filters,
            @RequestParam(defaultValue = "1") Long page,
            @RequestParam(defaultValue = "20") Long size) {
        Map<String, List<String>> parsed = parseFilters(filters);
        return ApiResponse.ok(service.page(keyword, parsed, page, size));
    }

    private Map<String, List<String>> parseFilters(List<String> raw) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (raw == null) return out;
        for (String entry : raw) {
            if (entry == null || entry.isBlank()) continue;
            int idx = entry.indexOf(':');
            if (idx <= 0) continue;
            String key = entry.substring(0, idx).trim();
            String valuesPart = entry.substring(idx + 1).trim();
            if (key.isEmpty() || valuesPart.isEmpty()) continue;
            List<String> values = Arrays.stream(valuesPart.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .toList();
            if (!values.isEmpty()) out.put(key, values);
        }
        return out;
    }
}