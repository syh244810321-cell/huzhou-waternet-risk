package com.waternet.backend.pressure.dto.request;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 全局压力参数修改请求。
 * <p>对应接口：{@code PUT /api/pressure/global}</p>
 */
@Data
public class GlobalPressureUpdateRequest {

    /** 全管网压力上限（MPa），取值 0~1.6 */
    @NotNull(message = "全局压力上限不能为空")
    @DecimalMin(value = "0.0", message = "压力数值超出合法范围（0~1.6MPa）")
    @DecimalMax(value = "1.6", message = "压力数值超出合法范围（0~1.6MPa）")
    private BigDecimal globalUpper;

    /** 全管网压力下限（MPa），取值 0~1.6，须小于上限 */
    @NotNull(message = "全局压力下限不能为空")
    @DecimalMin(value = "0.0", message = "压力数值超出合法范围（0~1.6MPa）")
    @DecimalMax(value = "1.6", message = "压力数值超出合法范围（0~1.6MPa）")
    private BigDecimal globalLower;

    /** 压力短时波动容忍值（MPa），取值 0~1.6 */
    @NotNull(message = "波动容忍值不能为空")
    @DecimalMin(value = "0.0", message = "压力数值超出合法范围（0~1.6MPa）")
    @DecimalMax(value = "1.6", message = "压力数值超出合法范围（0~1.6MPa）")
    private BigDecimal fluctuateTol;

    /** 全管网流量上限（m³/h），取值 0~1000；为 null 时不修改流量阈值 */
    @DecimalMin(value = "0.0", message = "流量数值超出合法范围（0~1000m³/h）")
    @DecimalMax(value = "1000.0", message = "流量数值超出合法范围（0~1000m³/h）")
    private BigDecimal globalFlowUpper;

    /** 全管网流量下限（m³/h），取值 0~1000，须小于上限 */
    @DecimalMin(value = "0.0", message = "流量数值超出合法范围（0~1000m³/h）")
    @DecimalMax(value = "1000.0", message = "流量数值超出合法范围（0~1000m³/h）")
    private BigDecimal globalFlowLower;

    /** 流量短时波动容忍值（m³/h），取值 0~1000；为 null 时不修改该值 */
    @DecimalMin(value = "0.0", message = "流量数值超出合法范围（0~1000m³/h）")
    @DecimalMax(value = "1000.0", message = "流量数值超出合法范围（0~1000m³/h）")
    private BigDecimal flowFluctuateTol;
}
