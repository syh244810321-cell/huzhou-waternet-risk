package com.waternet.backend.mapper.dto;

import lombok.Data;

/**
 * {@code pipe_topology.pipe_geom} 的端点坐标投影。
 *
 * <p>PostGIS geometry 列无法直接映射成业务对象，因此用
 * {@code ST_X/ST_Y(ST_StartPoint/ST_EndPoint(...))} 把一条 LineString 拆成
 * 起终点经纬度返回，供管网一张图（GIS）直接使用。
 */
@Data
public class PipeGeometryRow {

    /** 管段编号，对应 pipe_topology.pipe_no */
    private String pipeNo;

    /** 起点经度（LineString 第一个点，即 node_start 所在位置） */
    private Double fromLng;

    /** 起点纬度 */
    private Double fromLat;

    /** 终点经度（LineString 最后一个点，即 node_end 所在位置） */
    private Double toLng;

    /** 终点纬度 */
    private Double toLat;

    /** 管段真实长度（米），由 PostGIS 按椭球面量算 */
    private Double lengthM;
}
