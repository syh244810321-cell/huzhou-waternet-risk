package com.waternet.backend.pipes;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 管道基本信息表的一行记录（DemoPipes Excel 来源）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class PipePropertiesRow {
    private Long id;
    private String bh;
    private String szdls;
    private Map<String, Object> fields = new LinkedHashMap<>();
}