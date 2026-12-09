package com.waternet.backend.order.dto.request;

import lombok.Data;

/**
 * 抢修工单分页与条件筛选查询参数。
 * <p>对应接口：{@code GET /api/order/page}</p>
 */
@Data
public class RepairOrderPageQuery {

    private long page = 1;

    private long size = 10;

    /** 按关联设备 ID 筛选 */
    private String deviceId;

    /** 按工单状态筛选：0=待处理 1=处理中 2=已完成 */
    private Short orderStatus;

    /** 按漏损等级筛选：1~3 */
    private Short leakLevel;
}
