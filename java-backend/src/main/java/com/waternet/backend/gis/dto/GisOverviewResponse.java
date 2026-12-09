package com.waternet.backend.gis.dto;

import com.waternet.backend.zeromq.dto.response.DashboardSnapshotResponse;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/** 管网一张图聚合数据。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GisOverviewResponse {

    @Builder.Default
    private List<GisPipeSegmentDto> pipeSegments = new ArrayList<>();

    @Builder.Default
    private List<DashboardSnapshotResponse.DeviceReading> deviceReadings = new ArrayList<>();

    /**
     * 噪声仪异常指示（设备级 dB 超阈值），仅供参考，不代表漏点定位。
     */
    @Builder.Default
    private List<LeakPointDto> leakPoints = new ArrayList<>();

    /** AI 判定的疑似漏损管段（来自未结工单），与 pipeSegments 按管段编号关联 */
    @Builder.Default
    private List<AiLeakPipeDto> aiLeakPipes = new ArrayList<>();
}
