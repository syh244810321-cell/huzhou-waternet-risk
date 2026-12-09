package com.waternet.backend.pressure.dto.request;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import lombok.Data;

/**
 * 分区压力参数分页查询参数。
 * <p>对应接口：{@code GET /api/pressure/zone/list}</p>
 */
@Data
public class ZonePressurePageQuery {

    @Min(value = 1, message = "页码最小为1")
    private long pageNum = 1;

    @Min(value = 1, message = "每页条数最小为1")
    @Max(value = 100, message = "每页条数最大为100")
    private long pageSize = 10;
}
