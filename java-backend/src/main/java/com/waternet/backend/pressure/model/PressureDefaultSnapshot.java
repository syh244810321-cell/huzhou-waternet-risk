package com.waternet.backend.pressure.model;

import lombok.Builder;
import lombok.Data;

/**
 * {@code default-config.yml} 中 {@code pressure-default} 节点的内存快照（只读）。
 *
 * <p>用于参数初始化、缺失字段兜底及一键重置时的默认值来源。</p>
 */
@Data
@Builder
public class PressureDefaultSnapshot {

    /** 管网全局压力上限（MPa） */
    private double globalUpper;

    /** 管网全局压力下限（MPa） */
    private double globalLower;

    /** 压力短时波动容忍值（MPa） */
    private double fluctuateTol;

    /** 管网全局流量上限（m³/h） */
    private double globalFlowUpper;

    /** 管网全局流量下限（m³/h） */
    private double globalFlowLower;

    /** 流量短时波动容忍值（m³/h） */
    private double flowFluctuateTol;

    /** 分区默认压力上限（MPa） */
    private double zoneUpper;

    /** 分区默认压力下限（MPa） */
    private double zoneLower;

    /** 分区参数默认启用状态 */
    private boolean zoneStatus;
}
