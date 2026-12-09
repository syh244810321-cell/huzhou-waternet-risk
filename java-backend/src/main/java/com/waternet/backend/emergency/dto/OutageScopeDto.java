package com.waternet.backend.emergency.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 停水范围（按分区聚合，供 GIS 多边形渲染）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OutageScopeDto {

    private Integer zoneId;

    private String zoneName;

    /** 停水范围内节点 ID（含设备节点） */
    @Builder.Default
    private List<String> outageNodeIds = new ArrayList<>();
}
