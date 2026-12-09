package com.waternet.backend.zeromq.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * 实时看板快照（内存缓存，供 HTTP 轮询或 WebSocket 推送）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DashboardSnapshotResponse {

    /** 各设备最新聚合读数 */
    private List<DeviceReading> deviceReadings;

    /** 最近预警事件（Python AI 预警） */
    private List<AlarmEvent> recentAlarms;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DeviceReading {
        private String deviceId;
        /** 设备友好名称（看板展示） */
        private String deviceName;
        private Integer zoneId;
        private Short deviceType;
        private BigDecimal avgFlow;
        private BigDecimal avgPress;
        /** 噪声频率（Hz），噪声记录仪 IoT 读数 */
        private BigDecimal noiseFreq;
        /** 噪声分贝（dB），噪声记录仪 IoT 读数 */
        private BigDecimal noiseDb;
        /** 数据来源：1=MQTT 2=Modbus TCP */
        private Short dataSource;
        private Boolean isAbnormal;
        private String abnormalType;
        private LocalDateTime collectTime;
        private LocalDateTime receivedAt;
        /**
         * 数据是否已过期：{@code collectTime} 距今超过 {@code waternet.realtime.reading-ttl-seconds}。
         *
         * <p>由 {@code RealtimeDashboardService.snapshot()} 每次快照时按当前时间重算（派生值，不落库）。
         * 过期读数**仍然返回**，好让前端把设备标成"离线"而不是让它凭空消失；
         * 但**不参与报警判定** —— 否则采集一停，缓存里的旧读数会永远挂在图上装作还在工作。</p>
         */
        private Boolean stale;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AlarmEvent {
        private String eventType;
        private String msgId;
        private String deviceId;
        /** 漏损/异常关联设备名称 */
        private String deviceName;
        private Integer zoneId;
        private Short leakLevel;
        /** 漏损或异常位置（分区或 AI 研判位置） */
        private String leakLocation;
        /** 报警理由（人类可读） */
        private String alarmReason;
        private String title;
        private String description;
        private LocalDateTime eventTime;
        private LocalDateTime receivedAt;
        private boolean orderCreated;
        /** Python 算法事件类型：GRADUAL / BURST / UNKNOWN */
        private String algorithmEventType;
        /** Python 算法置信度 0~1 */
        private BigDecimal confidence;
        /** 证据来源：FLOW_BALANCE / PRESSURE_RESIDUAL / COMBINED 等 */
        private String evidenceType;
        /** 算法输出的候选管段 Top-K */
        private List<Map<String, Object>> candidatePipes;
        /** 建议处置措施 */
        private String suggestAction;
        /** 算法版本 */
        private String modelVersion;
    }
}
