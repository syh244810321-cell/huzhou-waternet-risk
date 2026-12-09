package com.waternet.backend.pressure.dto.request;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 分区压力参数修改请求。
 * <p>对应接口：{@code PUT /api/pressure/zone/{zoneId}}</p>
 */
@Data
public class ZonePressureUpdateRequest {

    /** 分区压力上限（MPa），取值 0~1.6 */
    @NotNull(message = "分区压力上限不能为空")
    @DecimalMin(value = "0.0", message = "压力数值超出合法范围（0~1.6MPa）")
    @DecimalMax(value = "1.6", message = "压力数值超出合法范围（0~1.6MPa）")
    private BigDecimal zoneUpper;

    /** 分区压力下限（MPa），取值 0~1.6，须小于上限 */
    @NotNull(message = "分区压力下限不能为空")
    @DecimalMin(value = "0.0", message = "压力数值超出合法范围（0~1.6MPa）")
    @DecimalMax(value = "1.6", message = "压力数值超出合法范围（0~1.6MPa）")
    private BigDecimal zoneLower;
}
