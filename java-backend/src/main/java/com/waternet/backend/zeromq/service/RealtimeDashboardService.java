package com.waternet.backend.zeromq.service;

import com.waternet.backend.dma.service.DmaQueryService;
import com.waternet.backend.iot.dto.internal.NormalizedIotReading;
import com.waternet.backend.iot.enums.IotAbnormalType;
import com.waternet.backend.zeromq.config.ZeroMqProperties;
import com.waternet.backend.zeromq.dto.message.AiAlarmMessage;
import com.waternet.backend.zeromq.dto.response.DashboardSnapshotResponse;
import com.waternet.backend.zeromq.util.ZmqJsonCodec;
import com.waternet.backend.zeromq.websocket.DashboardWebSocketHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * 实时看板数据缓存与 WebSocket 推送服务。
 *
 * <p>将 IoT 原始读数与 Python 预警事件缓存在内存，供前端看板轮询或 WebSocket 订阅。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RealtimeDashboardService {

    private static final int MAX_ALARM_EVENTS = 50;

    /**
     * 读数有效期（秒）：{@code collectTime} 距今超过它就算"过期"。
     *
     * <p>为什么需要它：{@code readingCache} 只有 put、**没有任何过期清理**。
     * 采集一停（IoT 模拟器挂了 / demo-stop 之后），缓存会永远冻结在最后一次读数上，
     * 于是"噪声异常点"永久挂在图上、大屏的压力流量也停在最后值 —— 看起来像系统还在正常工作。
     * 加了这个之后，过期读数会被标 {@code stale=true}，报警判定跳过它，前端可以标"离线"。</p>
     *
     * <p>≤ 0 表示不做过期判断（退回旧行为）。默认 300 秒 = 5 分钟，
     * 远大于 MQTT 5 秒 / Modbus 5 秒的上报周期，不会误杀正常数据。</p>
     */
    @Value("${waternet.realtime.reading-ttl-seconds:300}")
    private long readingTtlSeconds;

    private final DashboardWebSocketHandler webSocketHandler;
    private final ZmqJsonCodec jsonCodec;
    private final com.waternet.backend.iot.service.IotDeviceRegistryService deviceRegistry;
    private final DmaQueryService dmaQueryService;
    private final ZeroMqProperties zmqProperties;

    /** 设备最新聚合读数缓存，key = deviceId */
    private final ConcurrentHashMap<String, DashboardSnapshotResponse.DeviceReading> readingCache =
            new ConcurrentHashMap<>();

    /** 最近预警事件（FIFO，上限 50 条） */
    private final ConcurrentLinkedDeque<DashboardSnapshotResponse.AlarmEvent> alarmEvents =
            new ConcurrentLinkedDeque<>();

    /** 同设备同类型预警去重（key → 上次推送时间） */
    private final ConcurrentHashMap<String, LocalDateTime> recentAlarmDedup = new ConcurrentHashMap<>();

    /**
     * 更新 IoT 原始读数缓存并推送看板（MQTT / Modbus 入库成功后调用）。
     */
    public void publishIotReading(NormalizedIotReading reading) {
        DashboardSnapshotResponse.DeviceReading snapshot = DashboardSnapshotResponse.DeviceReading.builder()
                .deviceId(reading.getDeviceId())
                .deviceName(deviceRegistry.resolveDeviceName(reading.getDeviceId()))
                .zoneId(reading.getZoneId())
                .deviceType(reading.getDeviceType())
                .avgFlow(reading.getFlowValue())
                .avgPress(reading.getPressValue())
                .noiseFreq(reading.getNoiseFreq())
                .noiseDb(reading.getNoiseDb())
                .dataSource(reading.getDataSource() != null ? reading.getDataSource().getValue() : null)
                .isAbnormal(reading.isAbnormal())
                .abnormalType(reading.getAbnormalType())
                .collectTime(reading.getCollectTime())
                .receivedAt(LocalDateTime.now())
                .build();

        readingCache.put(reading.getDeviceId(), snapshot);

        if (reading.isAbnormal() && !IotAbnormalType.NONE.getCode().equals(reading.getAbnormalType())) {
            String dedupKey = "IOT:" + reading.getDeviceId() + ":" + reading.getAbnormalType();
            if (shouldEmitAlarm(dedupKey)) {
                String deviceName = deviceRegistry.resolveDeviceName(reading.getDeviceId());
                String location = resolveLeakLocation(reading.getZoneId(), null);
                String reason = resolveIotAbnormalLabel(reading.getAbnormalType());
                alarmEvents.addFirst(DashboardSnapshotResponse.AlarmEvent.builder()
                        .eventType("IOT_ABNORMAL")
                        .msgId(reading.getDeviceId() + "-" + reading.getCollectTime())
                        .deviceId(reading.getDeviceId())
                        .deviceName(deviceName)
                        .zoneId(reading.getZoneId())
                        .leakLocation(location)
                        .alarmReason(reason)
                        .title("IoT 传感异常")
                        .description(reason + "（flow=" + reading.getFlowValue()
                                + "，press=" + reading.getPressValue()
                                + "，noiseDb=" + reading.getNoiseDb() + "）")
                        .eventTime(reading.getCollectTime())
                        .receivedAt(LocalDateTime.now())
                        .orderCreated(false)
                        .build());
                trimAlarmEvents();
            }
        }

        broadcastSnapshot();
        log.debug("IoT 读数已推送看板: deviceId={}", reading.getDeviceId());
    }

    /**
     * 发布 Python AI 预警至看板，并标记是否已创建工单。
     */
    public void publishAiAlarm(AiAlarmMessage message, boolean orderCreated) {
        String deviceName = deviceRegistry.resolveDeviceName(message.getDeviceId());
        String location = resolveLeakLocation(message.getZoneId(), message.getLeakLocation());
        String reason = StringUtils.hasText(message.getAlarmDesc())
                ? message.getAlarmDesc()
                : "AI 研判漏损预警";
        alarmEvents.addFirst(DashboardSnapshotResponse.AlarmEvent.builder()
                .eventType("PYTHON_AI_ALARM")
                .msgId(message.getMsgId())
                .deviceId(message.getDeviceId())
                .deviceName(deviceName)
                .zoneId(message.getZoneId())
                .leakLevel(message.getLeakLevel())
                .leakLocation(location)
                .alarmReason(reason)
                .title("AI 漏损预警")
                .description(reason)
                .eventTime(message.getAlarmTime())
                .receivedAt(LocalDateTime.now())
                .orderCreated(orderCreated)
                .algorithmEventType(message.getEventType())
                .confidence(message.getConfidence())
                .evidenceType(message.getEvidenceType())
                .candidatePipes(message.getCandidatePipes())
                .suggestAction(message.getSuggestAction())
                .modelVersion(message.getModelVersion())
                .build());
        trimAlarmEvents();
        broadcastSnapshot();
        log.info("Python AI 预警已推送看板: deviceId={}, orderCreated={}", message.getDeviceId(), orderCreated);
    }

    /** 获取当前看板快照（HTTP 轮询接口使用） */
    public DashboardSnapshotResponse snapshot() {
        List<DashboardSnapshotResponse.DeviceReading> readings = new ArrayList<>(readingCache.values());
        markStale(readings);
        readings.sort(Comparator.comparing(DashboardSnapshotResponse.DeviceReading::getDeviceId));

        return DashboardSnapshotResponse.builder()
                .deviceReadings(readings)
                .recentAlarms(new ArrayList<>(alarmEvents))
                .build();
    }

    /**
     * 按当前时间给每条读数打上"是否过期"标记。
     *
     * <p>在快照出口处算而不是写缓存时算：过期是**随时间推移才成立**的，写缓存那一刻一定是新鲜的。
     * 同一个对象反复置位也幂等（值只取决于 collectTime 和当前时间），所以不必另存一份。</p>
     */
    private void markStale(List<DashboardSnapshotResponse.DeviceReading> readings) {
        LocalDateTime deadline = staleDeadline();
        for (DashboardSnapshotResponse.DeviceReading reading : readings) {
            reading.setStale(isStale(reading, deadline));
        }
    }

    /**
     * 最近有**新鲜读数**的设备数 —— 给"设备上报率"这类 KPI 用。
     *
     * <p>与 {@code readingCache.size()} 的区别：它排除过期读数。
     * 采集一停，这个数会跟着掉到 0，而 {@code pipe_device.device_status}（配置开关）不会 ——
     * 只看后者的话，数据全断了大屏仍报"100% 在线"。</p>
     */
    public int freshReadingCount() {
        LocalDateTime deadline = staleDeadline();
        int fresh = 0;
        for (DashboardSnapshotResponse.DeviceReading reading : readingCache.values()) {
            if (!isStale(reading, deadline)) {
                fresh++;
            }
        }
        return fresh;
    }

    /** 过期判定的时间界线；TTL ≤ 0（不判断过期）时返回 null */
    private LocalDateTime staleDeadline() {
        return readingTtlSeconds > 0 ? LocalDateTime.now().minusSeconds(readingTtlSeconds) : null;
    }

    private boolean isStale(DashboardSnapshotResponse.DeviceReading reading, LocalDateTime deadline) {
        return deadline != null && reading.getCollectTime() != null
                && reading.getCollectTime().isBefore(deadline);
    }

    public int readingCacheSize() {
        return readingCache.size();
    }

    public int alarmEventCount() {
        return alarmEvents.size();
    }

    private void trimAlarmEvents() {
        while (alarmEvents.size() > MAX_ALARM_EVENTS) {
            alarmEvents.removeLast();
        }
    }

    /**
     * 同一设备同一异常类型在配置窗口内只推送一次预警，避免轮询刷屏。
     */
    private boolean shouldEmitAlarm(String dedupKey) {
        int windowMinutes = zmqProperties.getAlarm().getDuplicateWindowMinutes();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime windowStart = now.minusMinutes(windowMinutes);

        LocalDateTime last = recentAlarmDedup.get(dedupKey);
        if (last != null && !last.isBefore(windowStart)) {
            return false;
        }
        recentAlarmDedup.put(dedupKey, now);
        return true;
    }

    private void broadcastSnapshot() {
        String json = jsonCodec.toJson(snapshot());
        if (StringUtils.hasText(json)) {
            webSocketHandler.broadcast(json);
        }
    }

    private String resolveLeakLocation(Integer zoneId, String leakLocation) {
        if (StringUtils.hasText(leakLocation)) {
            return leakLocation;
        }
        return resolveZoneName(zoneId);
    }

    private String resolveZoneName(Integer zoneId) {
        if (zoneId == null) {
            return "未知分区";
        }
        try {
            return dmaQueryService.loadZone(zoneId).getZoneName();
        } catch (Exception ex) {
            return "DMA-" + zoneId;
        }
    }

    private String resolveIotAbnormalLabel(String abnormalType) {
        if (!StringUtils.hasText(abnormalType)) {
            return "传感数据异常";
        }
        return switch (abnormalType.toUpperCase()) {
            case "PRESS_LOW" -> "压力低于下限";
            case "PRESS_HIGH" -> "压力高于上限";
            case "FLOW_SPIKE" -> "流量异常波动";
            case "NOISE_HIGH" -> "噪声分贝超标";
            default -> abnormalType;
        };
    }
}
