package com.waternet.backend.pressure.dto.request;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 管段（设备台账）预警阈值单独调控请求。
 * <p>对应接口：{@code PUT /api/pressure/device/{bh}}</p>
 */
@Data
public class DevicePressureUpdateRequest {

    /** 管段预警压力上限（MPa），取值 0~1.6 */
    @NotNull(message = "管段压力上限不能为空")
    @DecimalMin(value = "0.0", message = "压力数值超出合法范围（0~1.6MPa）")
    @DecimalMax(value = "1.6", message = "压力数值超出合法范围（0~1.6MPa）")
    private BigDecimal deviceUpper;

    /** 管段预警压力下限（MPa），取值 0~1.6，须小于上限 */
    @NotNull(message = "管段压力下限不能为空")
    @DecimalMin(value = "0.0", message = "压力数值超出合法范围（0~1.6MPa）")
    @DecimalMax(value = "1.6", message = "压力数值超出合法范围（0~1.6MPa）")
    private BigDecimal deviceLower;

    /** 管段预警流量上限（m³/h），取值 0~1000；为 null 时不修改该管段流量阈值 */
    @DecimalMin(value = "0.0", message = "流量数值超出合法范围（0~1000m³/h）")
    @DecimalMax(value = "1000.0", message = "流量数值超出合法范围（0~1000m³/h）")
    private BigDecimal deviceFlowUpper;

    /** 管段预警流量下限（m³/h），取值 0~1000，须小于上限 */
    @DecimalMin(value = "0.0", message = "流量数值超出合法范围（0~1000m³/h）")
    @DecimalMax(value = "1000.0", message = "流量数值超出合法范围（0~1000m³/h）")
    private BigDecimal deviceFlowLower;
}
