package com.waternet.backend.order.dto.request;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.math.BigDecimal;

/**
 * 抢修工单状态更新请求。
 *
 * <p>标记完工时需同时提交闭环信息：{@code actualCause} 与 {@code actionTaken} 必填，
 * 成本、停水时长、处置结论可选。</p>
 */
@Data
public class RepairOrderStatusUpdateRequest {

    /** 目标状态：0=待处理 1=处理中 2=已完成 */
    @NotNull(message = "工单状态不能为空")
    private Short orderStatus;

    /** 完工时填写：实际故障原因 */
    private String actualCause;

    /** 完工时填写：实际处置措施 */
    private String actionTaken;

    /** 完工时填写：抢修运维成本（元），可为空 */
    @DecimalMin(value = "0", message = "维修成本不能为负数")
    private BigDecimal repairCost;

    /** 完工时填写：停水时长（小时），可为空 */
    @DecimalMin(value = "0", message = "停水时长不能为负数")
    private BigDecimal downtimeHours;

    /** 完工时填写：处置结论，可为空 */
    private String outcome;
}
