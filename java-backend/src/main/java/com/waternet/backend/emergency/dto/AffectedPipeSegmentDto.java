package com.waternet.backend.emergency.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 受影响管段（GIS 线段着色：爆管 / 停水隔离）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AffectedPipeSegmentDto {

    private String pipeId;

    private String fromNode;

    private String toNode;

    private Integer zoneId;

    /** BURST=爆管损坏  OUTAGE=停水隔离管段  ISOLATED=关阀隔离 */
    private String status;

    private Integer diameterMm;
}
