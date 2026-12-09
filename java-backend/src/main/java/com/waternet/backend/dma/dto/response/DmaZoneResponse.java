package com.waternet.backend.dma.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * DMA 分区基础信息响应。
 * <p>对应接口：{@code GET /api/dma/list}</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DmaZoneResponse {

    /** 分区 ID */
    private Integer zoneId;

    /** 分区名称 */
    private String zoneName;

    /** 分区编码（水务国标编码，全局唯一） */
    private String zoneCode;

    /** 分区负责人用户 ID（可为 null） */
    private Integer adminUserId;

    /** 分区备注 */
    private String zoneRemark;
}
