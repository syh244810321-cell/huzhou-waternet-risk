package com.waternet.backend.iot.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 单设备流量/压力时序曲线数据（看板折线图）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class IotTimeseriesResponse {

    private String deviceId;
    private String deviceName;
    private Integer zoneId;
    private String zoneName;

    /** 时序点（按 collect_time 升序） */
    private List<Point> points;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Point {
        private LocalDateTime collectTime;
        private BigDecimal flowValue;
        private BigDecimal pressValue;
    }
}
