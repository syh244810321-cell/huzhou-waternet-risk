package com.waternet.backend.gis.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;

/** GIS 管网管段（含起止坐标与实时水力读数）。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GisPipeSegmentDto {

    private String pipeId;
    private Integer zoneId;
    private String fromNode;
    private String toNode;
    private Integer diameterMm;
    private Double fromLng;
    private Double fromLat;
    private Double toLng;
    private Double toLat;
    /**
     * 管段长度（米），取自 PostGIS {@code ST_Length(pipe_geom::geography)}；
     * {@code pipe_geom} 为空时为 null。
     */
    private Double lengthM;
    /** 管段代表流量 m³/h（两端设备均值） */
    private BigDecimal avgFlow;
    /** 管段代表压力 MPa */
    private BigDecimal avgPress;
}
