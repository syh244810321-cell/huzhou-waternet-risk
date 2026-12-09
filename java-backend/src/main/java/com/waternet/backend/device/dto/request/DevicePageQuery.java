package com.waternet.backend.device.dto.request;

import lombok.Data;

/**
 * 设备分页与多条件筛选查询参数。
 */
@Data
public class DevicePageQuery {

    private long page = 1;

    private long size = 10;

    /** 按 DMA 分区筛选 */
    private Integer zoneId;

    /** 按设备类型筛选：1~4 */
    private Short deviceType;

    /** 按在线状态筛选：true=在线 false=离线 */
    private Boolean deviceStatus;

    /** 按 MQTT 接入标识精准搜索 */
    private String mqttClientid;
}
