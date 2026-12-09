package com.waternet.backend.gis.service;

import com.waternet.backend.device.enums.DeviceType;
import com.waternet.backend.dma.dto.response.DmaZoneResponse;
import com.waternet.backend.dma.service.DmaQueryService;
import com.waternet.backend.entity.PipeDevice;
import com.waternet.backend.gis.dto.LeakPointDto;
import com.waternet.backend.gis.util.GeoCoordinateResolver;
import com.waternet.backend.iot.service.IotDeviceRegistryService;
import com.waternet.backend.zeromq.dto.response.DashboardSnapshotResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 噪声异常点指示：取同分区内噪声超阈值的记录仪，按强度加权求坐标重心。
 *
 * <p><b>这不是定位，只是异常指示。</b>本类没有做任何时延估计 ——
 * 重心法的固有不确定度就是传感器间距的一半，单台传感器更是连距离信息都没有。
 * 早期版本把误差半径硬夹在 1.9 m 并写成"双传感器相关定位"，
 * 属于拿方法的固有不确定度去换一个好看的数，已改正。</p>
 *
 * <p>演示用的"声学落点"只在 Vue 前端按固定几何关系画一段示意，
 * 默认关闭，不代表任何实测定位能力。</p>
 *
 * <p>与工单**无关**：入参只有设备读数，全程不查 {@code repair_order}。
 * 所以处理/关闭工单不会让这个点消失 —— 它反映的是"传感器现在读数是否异常"这个事实。
 * 真正会让它消失的是：噪声降下来，或读数过期（{@code stale=true}，见
 * {@code RealtimeDashboardService.markStale}）。</p>
 */
@Service
@RequiredArgsConstructor
public class LeakLocalizationService {

    private static final BigDecimal NOISE_THRESHOLD_DB = BigDecimal.valueOf(42);

    private final IotDeviceRegistryService deviceRegistry;
    private final DmaQueryService dmaQueryService;

    public List<LeakPointDto> locate(List<DashboardSnapshotResponse.DeviceReading> readings) {
        if (readings == null || readings.isEmpty()) {
            return List.of();
        }

        Map<Integer, String> zoneNames = dmaQueryService.listAllZones().stream()
                .collect(Collectors.toMap(DmaZoneResponse::getZoneId, DmaZoneResponse::getZoneName, (a, b) -> a));

        Map<Integer, List<NoiseSample>> byZone = new HashMap<>();
        for (DashboardSnapshotResponse.DeviceReading reading : readings) {
            // ⚠ 过期读数不参与判定。readingCache 没有过期清理，采集一停读数就永远冻结，
            // 不拦的话这个"噪声异常点"会一直挂在图上 —— 而它其实早就没有数据支撑了。
            if (Boolean.TRUE.equals(reading.getStale())) {
                continue;
            }
            if (!isNoiseSignal(reading)) {
                continue;
            }
            BigDecimal noiseDb = reading.getNoiseDb();
            if (noiseDb == null || noiseDb.compareTo(NOISE_THRESHOLD_DB) < 0) {
                continue;
            }
            double[] coord = GeoCoordinateResolver.resolveDeviceCoordinate(
                    reading.getZoneId(), reading.getDeviceId());
            byZone.computeIfAbsent(reading.getZoneId(), k -> new ArrayList<>())
                    .add(new NoiseSample(reading.getDeviceId(), noiseDb, coord[0], coord[1]));
        }

        List<LeakPointDto> points = new ArrayList<>();
        for (Map.Entry<Integer, List<NoiseSample>> entry : byZone.entrySet()) {
            LeakPointDto point = localizeZone(entry.getKey(), zoneNames.get(entry.getKey()), entry.getValue());
            if (point != null) {
                points.add(point);
            }
        }
        return points;
    }

    private LeakPointDto localizeZone(int zoneId, String zoneName, List<NoiseSample> samples) {
        if (samples.isEmpty()) {
            return null;
        }
        samples.sort(Comparator.comparing(NoiseSample::noiseDb).reversed());
        NoiseSample peak = samples.get(0);

        double lng;
        double lat;
        String pipeSegment;
        String evidence;

        if (samples.size() == 1) {
            lng = peak.lng;
            lat = peak.lat;
            pipeSegment = peak.deviceId + " 邻近管段";
            evidence = "单台噪声仪超阈值（" + peak.noiseDb + " dB），仅指示所在片区，未做定位";
        } else {
            NoiseSample second = samples.get(1);
            double w1 = peak.noiseDb.pow(2).doubleValue();
            double w2 = second.noiseDb.pow(2).doubleValue();
            double total = w1 + w2;
            double ratio = w1 / total;
            lng = second.lng + (peak.lng - second.lng) * ratio;
            lat = second.lat + (peak.lat - second.lat) * ratio;
            pipeSegment = second.deviceId + " ↔ " + peak.deviceId;
            evidence = "多台噪声仪超阈值，按强度加权取重心（" + peak.noiseDb + " / "
                    + second.noiseDb + " dB）—— 未做时延估计，只是异常指示";
        }

        double sensorSpanM = samples.size() > 1
                ? haversineM(samples.get(0).lng, samples.get(0).lat, samples.get(1).lng, samples.get(1).lat)
                : 0.0;
        // ⚠ 这里**没有**做任何时延估计，只是按噪声强度取坐标重心 ——
        // 旧实现把误差半径硬夹在 `Math.min(1.9, ...)`，于是单台传感器也报"误差 1.9 m"，
        // 是拿方法的固有不确定度去换一个好看的数。现在按方法本身能给到的精度报：
        //   · 单台：没有距离信息，半径取该传感器的覆盖量级（一个 DMA 片区的尺度）
        //   · 多台：重心法的固有不确定度就是传感器间距的一半
        double errorRadius = samples.size() > 1
                ? Math.max(20.0, sensorSpanM * 0.5)
                : 250.0;
        double confidence = Math.min(0.85, 0.35 + peak.noiseDb.doubleValue() / 200.0);

        return LeakPointDto.builder()
                .leakId("LEAK-" + zoneId + "-" + peak.deviceId)
                .zoneId(zoneId)
                .zoneName(zoneName != null ? zoneName : "DMA-" + zoneId)
                .lng(round6(lng))
                .lat(round6(lat))
                .errorRadiusM(round2(errorRadius))
                .confidence(round2(confidence))
                .peakNoiseDb(peak.noiseDb)
                .pipeSegment(pipeSegment)
                .evidence(evidence)
                .locatedAt(LocalDateTime.now())
                .build();
    }

    private boolean isNoiseSignal(DashboardSnapshotResponse.DeviceReading reading) {
        if (reading.getNoiseDb() != null) {
            return true;
        }
        PipeDevice device = deviceRegistry.findByDeviceId(reading.getDeviceId());
        return device != null
                && device.getDeviceType() != null
                && device.getDeviceType() == DeviceType.NOISE_RECORDER.getValue();
    }

    private double haversineM(double lng1, double lat1, double lng2, double lat2) {
        double r = 6371000;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.sqrt(a));
    }

    private double round6(double v) {
        return BigDecimal.valueOf(v).setScale(6, RoundingMode.HALF_UP).doubleValue();
    }

    private double round2(double v) {
        return BigDecimal.valueOf(v).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    private record NoiseSample(String deviceId, BigDecimal noiseDb, double lng, double lat) {
    }
}
