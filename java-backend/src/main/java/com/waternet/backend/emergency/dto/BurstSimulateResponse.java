package com.waternet.backend.emergency.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 爆管关阀 / 停水范围推演仿真结果。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BurstSimulateResponse {

    private Integer burstCount;

    private Integer valveCloseCount;

    private Integer affectedPipeCount;

    private Integer affectedDeviceCount;

    private Integer servedDeviceCount;

    private Integer unservedDeviceCount;

    private List<Integer> closedValveIds;

    private List<String> closedValveLabels;

    @Builder.Default
    private List<AffectedPipeSegmentDto> affectedSegments = new ArrayList<>();

    @Builder.Default
    private List<AffectedDeviceDto> affectedDevices = new ArrayList<>();

    @Builder.Default
    private List<OutageScopeDto> outageScopes = new ArrayList<>();

    @Builder.Default
    private List<EmergencyActionDto> actionPlan = new ArrayList<>();

    /** 停水通知范围与客服播报建议 */
    @Builder.Default
    private List<OutageNotifyDto> outageNotifications = new ArrayList<>();

    private String remark;
}
