package com.waternet.backend.device.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.common.PageResult;
import com.waternet.backend.device.dto.request.DeviceBatchDeleteRequest;
import com.waternet.backend.device.dto.request.DeviceCreateRequest;
import com.waternet.backend.device.dto.request.DevicePageQuery;
import com.waternet.backend.device.dto.request.DeviceStatusUpdateRequest;
import com.waternet.backend.device.dto.request.DeviceUpdateRequest;
import com.waternet.backend.device.dto.response.DeviceResponse;
import com.waternet.backend.device.dto.response.DeviceStatisticsResponse;
import com.waternet.backend.device.dto.response.MqttClientidCheckResponse;
import com.waternet.backend.device.enums.DeviceType;
import com.waternet.backend.dma.enums.DeviceUse;
import com.waternet.backend.entity.DeviceFlowPress;
import com.waternet.backend.entity.DeviceNoiseData;
import com.waternet.backend.entity.DmaZone;
import com.waternet.backend.entity.PipeDevice;
import com.waternet.backend.entity.RepairOrder;
import com.waternet.backend.mapper.DeviceFlowPressMapper;
import com.waternet.backend.mapper.DeviceNoiseDataMapper;
import com.waternet.backend.mapper.DmaZoneMapper;
import com.waternet.backend.mapper.PipeDeviceMapper;
import com.waternet.backend.mapper.RepairOrderMapper;
import com.waternet.backend.zeromq.service.RealtimeDashboardService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 管网设备台账 CRUD 服务：增删改查、状态管理、分区关联与统计。
 */
@Service
@RequiredArgsConstructor
public class PipeDeviceService {

    private final PipeDeviceMapper pipeDeviceMapper;
    private final DmaZoneMapper dmaZoneMapper;
    private final RepairOrderMapper repairOrderMapper;
    private final DeviceFlowPressMapper deviceFlowPressMapper;
    private final DeviceNoiseDataMapper deviceNoiseDataMapper;
    /** 只为 statistics() 取"上报中"设备数 —— 读的是内存里的实时读数缓存 */
    private final RealtimeDashboardService dashboardService;

    @Transactional
    public DeviceResponse create(DeviceCreateRequest request) {
        validateDeviceType(request.getDeviceType());
        validateZoneExists(request.getZoneId());
        assertMqttClientidUnique(request.getMqttClientid(), null);

        PipeDevice device = new PipeDevice();
        device.setDeviceId(UUID.randomUUID().toString());
        device.setDeviceName(request.getDeviceName().trim());
        device.setDeviceType(request.getDeviceType());
        device.setZoneId(request.getZoneId());
        device.setMqttClientid(request.getMqttClientid());
        device.setInstallTime(request.getInstallTime() != null ? request.getInstallTime() : LocalDateTime.now());
        device.setDeviceStatus(true);
        // device_use 默认 0（通用），若传入则校验合法性
        Short deviceUse = request.getDeviceUse() != null ? request.getDeviceUse() : (short) 0;
        validateDeviceUse(deviceUse);
        device.setDeviceUse(deviceUse);
        device.setIsDelete(false);
        pipeDeviceMapper.insert(device);
        return toResponse(device);
    }

    public DeviceResponse getById(String deviceId) {
        PipeDevice device = loadDevice(deviceId);
        return toResponse(device);
    }

    public List<DeviceResponse> listAll() {
        return pipeDeviceMapper.selectList(buildOrderWrapper())
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    public PageResult<DeviceResponse> page(DevicePageQuery query) {
        long page = Math.max(query.getPage(), 1);
        long size = Math.min(Math.max(query.getSize(), 1), 200);

        Page<PipeDevice> result = pipeDeviceMapper.selectPage(
                new Page<>(page, size),
                buildFilterWrapper(query));

        List<DeviceResponse> records = result.getRecords().stream()
                .map(this::toResponse)
                .collect(Collectors.toList());

        return PageResult.<DeviceResponse>builder()
                .records(records)
                .total(result.getTotal())
                .page(page)
                .size(size)
                .build();
    }

    @Transactional
    public DeviceResponse update(String deviceId, DeviceUpdateRequest request) {
        PipeDevice device = loadDevice(deviceId);

        if (request.getDeviceType() != null) {
            validateDeviceType(request.getDeviceType());
            device.setDeviceType(request.getDeviceType());
        }
        if (request.getZoneId() != null) {
            validateZoneExists(request.getZoneId());
            device.setZoneId(request.getZoneId());
        }
        if (request.getDeviceStatus() != null) {
            device.setDeviceStatus(request.getDeviceStatus());
        }
        if (StringUtils.hasText(request.getDeviceName())) {
            device.setDeviceName(request.getDeviceName().trim());
        }
        if (StringUtils.hasText(request.getMqttClientid())) {
            assertMqttClientidUnique(request.getMqttClientid(), deviceId);
            device.setMqttClientid(request.getMqttClientid());
        }
        if (request.getInstallTime() != null) {
            device.setInstallTime(request.getInstallTime());
        }
        if (request.getDeviceUse() != null) {
            validateDeviceUse(request.getDeviceUse());
            device.setDeviceUse(request.getDeviceUse());
        }

        pipeDeviceMapper.updateById(device);
        return toResponse(device);
    }

    @Transactional
    public DeviceResponse updateStatus(String deviceId, DeviceStatusUpdateRequest request) {
        PipeDevice device = loadDevice(deviceId);
        device.setDeviceStatus(request.getDeviceStatus());
        pipeDeviceMapper.updateById(device);
        return toResponse(device);
    }

    @Transactional
    public void delete(String deviceId) {
        loadDevice(deviceId);
        assertNoRelations(deviceId);
        pipeDeviceMapper.deleteById(deviceId);
    }

    @Transactional
    public void batchDelete(DeviceBatchDeleteRequest request) {
        for (String deviceId : request.getDeviceIds()) {
            delete(deviceId);
        }
    }

    public List<DeviceResponse> listByZone(Integer zoneId) {
        validateZoneExists(zoneId);
        return pipeDeviceMapper.selectList(buildOrderWrapper()
                        .eq(PipeDevice::getZoneId, zoneId))
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    public MqttClientidCheckResponse checkMqttClientid(String mqttClientid, String excludeDeviceId) {
        if (!StringUtils.hasText(mqttClientid)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "MQTT接入标识不能为空");
        }
        boolean available = !existsMqttClientid(mqttClientid, excludeDeviceId);
        return new MqttClientidCheckResponse(available);
    }

    public DeviceStatisticsResponse statistics() {
        long total = pipeDeviceMapper.selectCount(new LambdaQueryWrapper<>());
        long online = pipeDeviceMapper.selectCount(new LambdaQueryWrapper<PipeDevice>()
                .eq(PipeDevice::getDeviceStatus, true));
        return DeviceStatisticsResponse.builder()
                .total(total)
                .online(online)
                .offline(total - online)
                // 上报中 = 最近有新鲜读数的设备数。跟 online（配置开关）分开报：
                // 采集断了 online 还是满的，只有 reporting 会掉下来 ——
                // 大屏的"在线率"要看这个，否则数据全停了还显示 100% 在线。
                .reporting(dashboardService.freshReadingCount())
                .build();
    }

    private PipeDevice loadDevice(String deviceId) {
        PipeDevice device = pipeDeviceMapper.selectById(deviceId);
        if (device == null) {
            throw new BusinessException(ErrorCode.DEVICE_NOT_FOUND);
        }
        return device;
    }

    private void validateDeviceType(Short deviceType) {
        if (!DeviceType.isValid(deviceType)) {
            throw new BusinessException(ErrorCode.DEVICE_TYPE_INVALID);
        }
    }

    private void validateDeviceUse(Short deviceUse) {
        if (!DeviceUse.isValid(deviceUse)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "设备用途类型不合法，合法值：0=通用, 1=进水监测, 2=用水终端");
        }
    }

    private void validateZoneExists(Integer zoneId) {
        DmaZone zone = dmaZoneMapper.selectById(zoneId);
        if (zone == null || Boolean.TRUE.equals(zone.getIsDelete())) {
            throw new BusinessException(ErrorCode.ZONE_NOT_FOUND);
        }
    }

    private void assertMqttClientidUnique(String mqttClientid, String excludeDeviceId) {
        if (existsMqttClientid(mqttClientid, excludeDeviceId)) {
            throw new BusinessException(ErrorCode.MQTT_CLIENT_ID_EXISTS);
        }
    }

    private boolean existsMqttClientid(String mqttClientid, String excludeDeviceId) {
        LambdaQueryWrapper<PipeDevice> wrapper = new LambdaQueryWrapper<PipeDevice>()
                .eq(PipeDevice::getMqttClientid, mqttClientid);
        if (StringUtils.hasText(excludeDeviceId)) {
            wrapper.ne(PipeDevice::getDeviceId, excludeDeviceId);
        }
        return pipeDeviceMapper.selectCount(wrapper) > 0;
    }

    /** 删除前校验：存在工单或时序数据则禁止删除 */
    private void assertNoRelations(String deviceId) {
        long orderCount = repairOrderMapper.selectCount(new LambdaQueryWrapper<RepairOrder>()
                .eq(RepairOrder::getDeviceId, deviceId));
        if (orderCount > 0) {
            throw new BusinessException(ErrorCode.DEVICE_HAS_RELATIONS);
        }

        long flowCount = deviceFlowPressMapper.selectCount(new LambdaQueryWrapper<DeviceFlowPress>()
                .eq(DeviceFlowPress::getDeviceId, deviceId)
                .last("LIMIT 1"));
        if (flowCount > 0) {
            throw new BusinessException(ErrorCode.DEVICE_HAS_RELATIONS);
        }

        long noiseCount = deviceNoiseDataMapper.selectCount(new LambdaQueryWrapper<DeviceNoiseData>()
                .eq(DeviceNoiseData::getDeviceId, deviceId)
                .last("LIMIT 1"));
        if (noiseCount > 0) {
            throw new BusinessException(ErrorCode.DEVICE_HAS_RELATIONS);
        }
    }

    private LambdaQueryWrapper<PipeDevice> buildOrderWrapper() {
        return new LambdaQueryWrapper<PipeDevice>()
                .orderByDesc(PipeDevice::getInstallTime);
    }

    private LambdaQueryWrapper<PipeDevice> buildFilterWrapper(DevicePageQuery query) {
        LambdaQueryWrapper<PipeDevice> wrapper = buildOrderWrapper();
        if (query.getZoneId() != null) {
            wrapper.eq(PipeDevice::getZoneId, query.getZoneId());
        }
        if (query.getDeviceType() != null) {
            wrapper.eq(PipeDevice::getDeviceType, query.getDeviceType());
        }
        if (query.getDeviceStatus() != null) {
            wrapper.eq(PipeDevice::getDeviceStatus, query.getDeviceStatus());
        }
        if (StringUtils.hasText(query.getMqttClientid())) {
            wrapper.eq(PipeDevice::getMqttClientid, query.getMqttClientid());
        }
        return wrapper;
    }

    private DeviceResponse toResponse(PipeDevice device) {
        DmaZone zone = dmaZoneMapper.selectById(device.getZoneId());
        return DeviceResponse.builder()
                .deviceId(device.getDeviceId())
                .deviceName(device.getDeviceName())
                .deviceType(device.getDeviceType())
                .deviceTypeName(resolveDeviceTypeName(device.getDeviceType()))
                .zoneId(device.getZoneId())
                .zoneName(zone != null ? zone.getZoneName() : null)
                .installTime(device.getInstallTime())
                .deviceStatus(device.getDeviceStatus())
                .mqttClientid(device.getMqttClientid())
                .deviceUse(device.getDeviceUse())
                .deviceUseName(resolveDeviceUseName(device.getDeviceUse()))
                .build();
    }

    private String resolveDeviceTypeName(Short deviceType) {
        try {
            return DeviceType.fromValue(deviceType).getLabel();
        } catch (IllegalArgumentException ex) {
            return "未知类型";
        }
    }

    private String resolveDeviceUseName(Short deviceUse) {
        if (deviceUse == null) {
            return DeviceUse.GENERAL.getLabel();
        }
        try {
            return DeviceUse.fromValue(deviceUse).getLabel();
        } catch (IllegalArgumentException ex) {
            return "未知用途";
        }
    }
}
