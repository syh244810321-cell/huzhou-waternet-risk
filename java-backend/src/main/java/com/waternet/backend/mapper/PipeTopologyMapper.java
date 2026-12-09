package com.waternet.backend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.waternet.backend.entity.PipeTopology;
import com.waternet.backend.mapper.dto.PipeGeometryRow;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

public interface PipeTopologyMapper extends BaseMapper<PipeTopology> {

    /**
     * 取出所有已写入几何的管段端点坐标（供管网一张图使用）。
     *
     * <p>只返回 {@code pipe_geom IS NOT NULL} 的行；未写几何的管段由调用方回退到
     * {@code GeoCoordinateResolver} 推算坐标。
     */
    @Select("""
            SELECT pipe_no                                                    AS pipeNo,
                   ST_X(ST_StartPoint(pipe_geom))                             AS fromLng,
                   ST_Y(ST_StartPoint(pipe_geom))                             AS fromLat,
                   ST_X(ST_EndPoint(pipe_geom))                               AS toLng,
                   ST_Y(ST_EndPoint(pipe_geom))                               AS toLat,
                   ST_Length(pipe_geom::geography)                            AS lengthM
              FROM pipe_topology
             WHERE pipe_geom IS NOT NULL
             ORDER BY pipe_id
            """)
    List<PipeGeometryRow> selectGeometries();

    /**
     * 写入/更新一条管段的几何：由起终点经纬度构造 LineString(4326)。
     *
     * @return 受影响行数（1 = 成功，0 = pipe_no 不存在）
     */
    @Update("""
            UPDATE pipe_topology
               SET pipe_geom = ST_SetSRID(
                       ST_MakeLine(ST_MakePoint(#{fromLng}, #{fromLat}),
                                   ST_MakePoint(#{toLng},   #{toLat})),
                       4326)
             WHERE pipe_no = #{pipeNo}
            """)
    int updateGeometry(@Param("pipeNo") String pipeNo,
                       @Param("fromLng") double fromLng,
                       @Param("fromLat") double fromLat,
                       @Param("toLng") double toLng,
                       @Param("toLat") double toLat);

    /** 统计还没有几何的管段数量，用于判断是否需要回填 */
    @Select("SELECT COUNT(*) FROM pipe_topology WHERE pipe_geom IS NULL")
    long countWithoutGeometry();
}
