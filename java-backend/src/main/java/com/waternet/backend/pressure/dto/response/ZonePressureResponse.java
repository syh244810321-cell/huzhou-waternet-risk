package com.waternet.backend.pressure.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 单个 DMA 分区压力参数响应。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ZonePressureResponse {

    private Integer zoneId;

    /** 分区名称（来自 dma_zone 表） */
    private String zoneName;

    /** 分区压力上限（MPa） */
    private Double zoneUpper;

    /** 分区压力下限（MPa） */
    private Double zoneLower;

    /** 分区参数启用状态 */
    private Boolean zoneStatus;
}
