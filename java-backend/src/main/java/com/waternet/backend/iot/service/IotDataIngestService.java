package com.waternet.backend.iot.service;

import com.waternet.backend.device.enums.DeviceType;
import com.waternet.backend.entity.DeviceFlowPress;
import com.waternet.backend.entity.DeviceNoiseData;
import com.waternet.backend.iot.dto.internal.NormalizedIotReading;
import com.waternet.backend.iot.enums.IotDataSource;
import com.waternet.backend.mapper.DeviceFlowPressMapper;
import com.waternet.backend.mapper.DeviceNoiseDataMapper;
import com.waternet.backend.zeromq.service.RealtimeDashboardService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * IoT 异构数据标准化入库服务。
 *
 * <p>根据设备类型写入 {@code device_flow_press} 或 {@code device_noise_data}，
 * 成功后触发看板 WebSocket 推送。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class IotDataIngestService {

    private final DeviceFlowPressMapper flowPressMapper;
    private final DeviceNoiseDataMapper noiseDataMapper;
    private final RealtimeDashboardService dashboardService;
    private final IotStatusService statusService;

    /**
     * 持久化标准化读数并推送看板。
     *
     * @return {@code true} 入库成功；重复主键或写入失败返回 {@code false}
     */
    @Transactional
    public boolean ingest(NormalizedIotReading reading) {
        if (reading == null) {
            return false;
        }

        boolean saved;
        if (reading.getDeviceType() != null
                && reading.getDeviceType() == DeviceType.NOISE_RECORDER.getValue()) {
            saved = saveNoise(reading);
        } else {
            saved = saveFlowPress(reading);
        }

        if (saved) {
            statusService.recordIngest(reading.getDataSource());
            dashboardService.publishIotReading(reading);
            log.info("IoT 数据已入库: deviceId={}, source={}, collectTime={}",
                    reading.getDeviceId(), reading.getDataSource(), reading.getCollectTime());
        }
        return saved;
    }

    private boolean saveFlowPress(NormalizedIotReading reading) {
        if (reading.getFlowValue() == null && reading.getPressValue() == null) {
            log.warn("流量压力读数均为空，跳过入库: deviceId={}", reading.getDeviceId());
            return false;
        }

        DeviceFlowPress row = new DeviceFlowPress();
        row.setDeviceId(reading.getDeviceId());
        row.setCollectTime(reading.getCollectTime());
        row.setFlowValue(reading.getFlowValue());
        row.setPressValue(reading.getPressValue());
        row.setDataSource(reading.getDataSource().getValue());

        try {
            return flowPressMapper.insert(row) > 0;
        } catch (DuplicateKeyException ex) {
            log.debug("重复采集时刻，跳过: deviceId={}, collectTime={}",
                    reading.getDeviceId(), reading.getCollectTime());
            return false;
        }
    }

    private boolean saveNoise(NormalizedIotReading reading) {
        DeviceNoiseData row = new DeviceNoiseData();
        row.setDeviceId(reading.getDeviceId());
        row.setCollectTime(reading.getCollectTime());
        row.setNoiseFreq(reading.getNoiseFreq());
        row.setNoiseDb(reading.getNoiseDb());
        row.setRawBinary(reading.getRawBinary());

        try {
            return noiseDataMapper.insert(row) > 0;
        } catch (DuplicateKeyException ex) {
            log.debug("重复采集时刻，跳过: deviceId={}, collectTime={}",
                    reading.getDeviceId(), reading.getCollectTime());
            return false;
        }
    }
}
