package com.waternet.backend.pipes;

import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 管道基本信息表 - 多维筛选项。
 */
@Data
public class PipePropertiesFilters {

    private Map<String, List<FilterValue>> values;

    @Data
    @lombok.AllArgsConstructor
    @lombok.NoArgsConstructor
    public static class FilterValue {
        private String value;
        private int count;
    }
}