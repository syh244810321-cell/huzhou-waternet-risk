package com.waternet.backend.pressure.model;

import lombok.Data;

import java.util.concurrent.ConcurrentHashMap;

/**
 * {@code config.yml} 中 {@code pressure-config} 节点的内存快照（可读写）。
 *
 * <p>分区参数使用 {@link ConcurrentHashMap} 缓存，配合文件写入锁保证并发安全。</p>
 */
@Data
public class PressureUserSnapshot {

    /** 用户修改后的全局压力上限（MPa），为 null 时表示沿用默认配置 */
    private Double globalUpper;

    /** 用户修改后的全局压力下限（MPa） */
    private Double globalLower;

    /** 用户修改后的波动容忍值（MPa） */
    private Double fluctuateTol;

    /** 用户修改后的全局流量上限（m³/h），为 null 时表示沿用默认配置 */
    private Double globalFlowUpper;

    /** 用户修改后的全局流量下限（m³/h） */
    private Double globalFlowLower;

    /** 用户修改后的流量波动容忍值（m³/h） */
    private Double flowFluctuateTol;

    /**
     * 分区参数集合，key = zoneId。
     * 未出现在 map 中的分区在查询时自动兜底 {@link PressureDefaultSnapshot} 中的分区默认值。
     */
    private final ConcurrentHashMap<Integer, ZonePressureEntry> zoneList = new ConcurrentHashMap<>();

    /**
     * 管段（设备台账）单独调控的阈值集合，key = 管段编号 bh。
     * 未出现在 map 中的管段统一沿用全局阈值。
     */
    private final ConcurrentHashMap<String, DevicePressureEntry> deviceList = new ConcurrentHashMap<>();
}
