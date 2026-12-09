package com.waternet.backend.gis.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * 噪声异常指示结果：取超阈值噪声仪按强度加权的坐标重心。
 *
 * <p>不是漏点定位，只说明"这一带的噪声仪读数异常"，供现场复核参考。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LeakPointDto {

    private String leakId;
    private Integer zoneId;
    private String zoneName;
    private Double lng;
    private Double lat;
    /** 指示范围半径（米）。单台传感器按覆盖量级、多台按间距一半估算，非定位误差 */
    private Double errorRadiusM;
    /** 置信度 0~1 */
    private Double confidence;
    private BigDecimal peakNoiseDb;
    private String pipeSegment;
    private String evidence;
    private LocalDateTime locatedAt;
}
