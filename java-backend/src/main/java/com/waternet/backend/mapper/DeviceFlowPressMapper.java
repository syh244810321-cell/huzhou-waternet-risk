package com.waternet.backend.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.waternet.backend.entity.DeviceFlowPress;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 压力流量时序数据 Mapper。
 * <p>除基础 CRUD 外，提供看板折线图所需的近期时序点查询。</p>
 */
public interface DeviceFlowPressMapper extends BaseMapper<DeviceFlowPress> {

    /**
     * 查询单设备近期流量/压力时序点（看板折线图专用）。
     */
    @Select("""
            SELECT device_id, collect_time, flow_value, press_value, data_source
            FROM device_flow_press
            WHERE device_id = #{deviceId}
              AND collect_time >= #{since}
            ORDER BY collect_time ASC
            LIMIT #{limit}
            """)
    List<DeviceFlowPress> selectRecentTimeseries(
            @Param("deviceId") String deviceId,
            @Param("since") LocalDateTime since,
            @Param("limit") int limit);
}