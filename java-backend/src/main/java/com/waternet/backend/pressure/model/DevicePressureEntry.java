package com.waternet.backend.pressure.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 单个管段（设备台账）的预警阈值单独调控项（对应 {@code config.yml} 中 {@code device-list} 的一个条目）。
 *
 * <p>key = 管段编号 {@code bh}；未出现在 {@code device-list} 中的管段统一沿用全局阈值。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DevicePressureEntry {

    /** 管段预警压力上限（MPa） */
    private Double deviceUpper;

    /** 管段预警压力下限（MPa） */
    private Double deviceLower;

    /** 管段预警流量上限（m³/h） */
    private Double deviceFlowUpper;

    /** 管段预警流量下限（m³/h） */
    private Double deviceFlowLower;

    /** 是否启用该管段的独立阈值：true 启用 / false 停用（停用后沿用全局阈值） */
    private Boolean deviceStatus;
}
