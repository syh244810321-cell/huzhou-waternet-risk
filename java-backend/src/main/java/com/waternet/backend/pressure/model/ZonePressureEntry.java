package com.waternet.backend.pressure.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 单个 DMA 分区的压力调度参数（对应 {@code config.yml} 中 {@code zone-list} 的一个条目）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ZonePressureEntry {

    /** 分区压力上限（MPa） */
    private Double zoneUpper;

    /** 分区压力下限（MPa） */
    private Double zoneLower;

    /** 分区参数启用状态：true 启用 / false 禁用 */
    private Boolean zoneStatus;
}
