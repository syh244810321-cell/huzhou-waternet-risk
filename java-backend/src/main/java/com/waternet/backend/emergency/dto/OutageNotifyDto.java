package com.waternet.backend.emergency.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/** 停水通知范围（爆管分析关阀输出）。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OutageNotifyDto {

    private Integer zoneId;
    private String zoneName;
    /** 停水影响片区描述 */
    private String affectedArea;
    @Builder.Default
    private List<String> affectedDevices = new ArrayList<>();
    /** 客服/调度通知文案 */
    private String notifyMessage;
    private Integer priority;
}
