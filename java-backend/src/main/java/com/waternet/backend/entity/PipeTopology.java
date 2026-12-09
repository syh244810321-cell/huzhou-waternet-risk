package com.waternet.backend.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * pipe_geom 为 PostGIS geometry 类型，业务查询时通过自定义 SQL / ST_AsText 处理。
 *
 * <p>{@code pipeGeom} 标记为 {@code select = false}：PostGIS geometry 列经 JDBC 取回的是
 * 十六进制 EWKB 串，对业务没有意义；排除出 SELECT 列表既能避免无谓的反序列化，
 * 也避免 geometry 列非空后影响 {@code selectList} 的列映射。需要坐标请用
 * {@link com.waternet.backend.mapper.PipeTopologyMapper#selectGeometries()}。
 */
@Data
@TableName("pipe_topology")
public class PipeTopology {

    @TableId(value = "pipe_id", type = IdType.AUTO)
    private Integer pipeId;

    private String pipeNo;

    private Integer pipeDiameter;

    private String pipeMaterial;

    private Integer zoneId;

    @TableField(select = false)
    private String pipeGeom;

    private String nodeStart;

    private String nodeEnd;
}
