package com.waternet.backend.pressure.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 单个管段（设备台账）的预警阈值响应。
 *
 * <p>管段未单独调控时，上下限直接回填全局统一阈值，前端据此展示"沿用全局"。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DevicePressureResponse {

    /** 管段编号（设备台账 bh） */
    private String bh;

    /** 管段预警压力上限（MPa），未单独调控时为全局上限 */
    private Double deviceUpper;

    /** 管段预警压力下限（MPa），未单独调控时为全局下限 */
    private Double deviceLower;

    /** 管段预警流量上限（m³/h），未单独调控时为全局流量上限 */
    private Double deviceFlowUpper;

    /** 管段预警流量下限（m³/h），未单独调控时为全局流量下限 */
    private Double deviceFlowLower;

    /** 该管段独立阈值启用状态 */
    private Boolean deviceStatus;
}
