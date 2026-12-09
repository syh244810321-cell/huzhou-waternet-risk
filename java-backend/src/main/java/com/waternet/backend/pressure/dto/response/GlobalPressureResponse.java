package com.waternet.backend.pressure.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 全局压力参数响应。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GlobalPressureResponse {

    /** 全管网压力上限（MPa） */
    private Double globalUpper;

    /** 全管网压力下限（MPa） */
    private Double globalLower;

    /** 压力短时波动容忍值（MPa） */
    private Double fluctuateTol;

    /** 全管网流量上限（m³/h） */
    private Double globalFlowUpper;

    /** 全管网流量下限（m³/h） */
    private Double globalFlowLower;

    /** 流量短时波动容忍值（m³/h） */
    private Double flowFluctuateTol;
}
