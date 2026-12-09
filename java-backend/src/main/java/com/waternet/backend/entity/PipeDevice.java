package com.waternet.backend.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 管网资产设备实体，对应 pipe_device 表。
 * <ul>
 *   <li>device_type：1=压力计 2=噪声记录仪 3=电动阀门 4=电磁流量计</li>
 *   <li>device_use：0=通用/未分类 1=分区进水监测 2=用水终端计量</li>
 * </ul>
 */
@Data
@TableName("pipe_device")
public class PipeDevice {

    @TableId("device_id")
    private String deviceId;

    /** 设备友好名称，供台账与看板展示 */
    private String deviceName;

    private Short deviceType;

    private Integer zoneId;

    private LocalDateTime installTime;

    private Boolean deviceStatus;

    private String mqttClientid;

    /** 设备用途：0=通用 1=进水监测 2=用水终端 */
    private Short deviceUse;

    /** 设备安装的管段编号（对应 pipe_topology.pipe_no） */
    private String pipeNo;

    @TableLogic
    private Boolean isDelete;
}
