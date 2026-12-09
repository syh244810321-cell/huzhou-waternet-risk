package com.waternet.backend.iot.service;

import com.waternet.backend.entity.DeviceFlowPress;
import com.waternet.backend.entity.DmaZone;
import com.waternet.backend.entity.PipeDevice;
import com.waternet.backend.iot.dto.response.IotTimeseriesResponse;
import com.waternet.backend.mapper.DeviceFlowPressMapper;
import com.waternet.backend.mapper.DmaZoneMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;

/**
 * IoT 时序曲线查询服务（从 {@code device_flow_press} 读取近期采样点）。
 */
@Service
@RequiredArgsConstructor
public class IotTimeseriesService {

    private static final int MAX_POINTS = 120;

    private final DeviceFlowPressMapper flowPressMapper;
    private final IotDeviceRegistryService deviceRegistry;
    private final DmaZoneMapper zoneMapper;

    public IotTimeseriesResponse query(String deviceId, int minutes) {
        PipeDevice device = deviceRegistry.findByDeviceId(deviceId);
        if (device == null) {
            return IotTimeseriesResponse.builder()
                    .deviceId(deviceId)
                    .deviceName(deviceId)
                    .points(List.of())
                    .build();
        }

        int windowMinutes = Math.min(Math.max(minutes, 5), 120);
        LocalDateTime since = LocalDateTime.now().minusMinutes(windowMinutes);

        List<DeviceFlowPress> rows = flowPressMapper.selectRecentTimeseries(deviceId, since, MAX_POINTS);
        DmaZone zone = zoneMapper.selectById(device.getZoneId());

        List<IotTimeseriesResponse.Point> points = rows.stream()
                .map(row -> IotTimeseriesResponse.Point.builder()
                        .collectTime(row.getCollectTime())
                        .flowValue(row.getFlowValue())
                        .pressValue(row.getPressValue())
                        .build())
                .toList();

        return IotTimeseriesResponse.builder()
                .deviceId(deviceId)
                .deviceName(deviceRegistry.resolveDeviceName(deviceId))
                .zoneId(device.getZoneId())
                .zoneName(zone != null ? zone.getZoneName() : null)
                .points(points)
                .build();
    }

    /**
     * 列出可用于时序看板的设备（电磁流量计 + 压力计，排除纯噪声设备）。
     */
    public List<IotTimeseriesResponse> listChartDevices() {
        return deviceRegistry.findAll().stream()
                .filter(d -> d.getDeviceType() != null
                        && (d.getDeviceType() == 1 || d.getDeviceType() == 4))
                .sorted(Comparator
                        .comparing(PipeDevice::getZoneId, Comparator.nullsLast(Integer::compareTo))
                        .thenComparing(d -> deviceRegistry.resolveDeviceName(d.getDeviceId())))
                .map(d -> IotTimeseriesResponse.builder()
                        .deviceId(d.getDeviceId())
                        .deviceName(deviceRegistry.resolveDeviceName(d.getDeviceId()))
                        .zoneId(d.getZoneId())
                        .build())
                .toList();
    }
}
