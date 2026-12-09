package com.waternet.backend.zeromq.service;

import com.waternet.backend.device.enums.DeviceType;
import com.waternet.backend.entity.PipeDevice;
import com.waternet.backend.mapper.PipeDeviceMapper;
import com.waternet.backend.zeromq.protocol.ZmqMessageProtocol;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;

/**
 * 跨语言消息通用校验服务。
 *
 * <p>校验 msgId、来源、设备/分区合法性及数值值域，脏数据统一丢弃并记录日志。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ZmqMessageValidationService {

    private static final BigDecimal FLOW_MAX = BigDecimal.valueOf(ZmqMessageProtocol.FLOW_MAX);
    private static final BigDecimal PRESS_MAX = BigDecimal.valueOf(ZmqMessageProtocol.PRESS_MAX);
    private static final BigDecimal CONFIDENCE_MAX = BigDecimal.valueOf(ZmqMessageProtocol.CONFIDENCE_MAX);

    private final PipeDeviceMapper deviceMapper;
    private final com.waternet.backend.dma.service.DmaQueryService dmaQueryService;

    /**
     * 校验 msgId 非空。
     *
     * @return {@code true} 通过
     */
    public boolean validateMsgId(String msgId) {
        if (!StringUtils.hasText(msgId)) {
            log.warn("消息关键字段缺失：msgId 为空，判定为脏数据已丢弃");
            return false;
        }
        return true;
    }

    /**
     * 校验设备存在且分区合法，并核对消息中 zoneId 与设备归属一致。
     *
     * @return 校验通过的设备实体；不通过返回 {@code null}
     */
    public PipeDevice validateDeviceAndZone(String deviceId, Integer zoneId) {
        if (!StringUtils.hasText(deviceId) || zoneId == null) {
            log.warn("消息关键字段缺失：deviceId 或 zoneId 为空，判定为脏数据已丢弃");
            return null;
        }

        dmaQueryService.loadZone(zoneId);

        PipeDevice device = deviceMapper.selectById(deviceId.trim());
        if (device == null) {
            log.warn("关联设备不存在，数据丢弃: deviceId={}", deviceId);
            return null;
        }

        if (!zoneId.equals(device.getZoneId())) {
            log.warn("设备与分区归属不一致，数据丢弃: deviceId={}, msgZoneId={}, deviceZoneId={}",
                    deviceId, zoneId, device.getZoneId());
            return null;
        }
        return device;
    }

    /** 校验设备类型值域 1~4 */
    public boolean validateDeviceType(Short deviceType) {
        if (!DeviceType.isValid(deviceType)) {
            log.warn("设备类型不合法，数据丢弃: deviceType={}", deviceType);
            return false;
        }
        return true;
    }

    /** 校验流量值域 0~500 m³/h（允许 null 表示该设备无流量读数） */
    public boolean validateFlowRange(BigDecimal flow, String fieldName) {
        if (flow == null) {
            return true;
        }
        if (flow.compareTo(BigDecimal.ZERO) < 0 || flow.compareTo(FLOW_MAX) > 0) {
            log.warn("流量数值超出合法范围(0~500)，数据丢弃: {}={}", fieldName, flow);
            return false;
        }
        return true;
    }

    /** 校验压力值域 0~1.6 MPa（允许 null） */
    public boolean validatePressRange(BigDecimal press, String fieldName) {
        if (press == null) {
            return true;
        }
        if (press.compareTo(BigDecimal.ZERO) < 0 || press.compareTo(PRESS_MAX) > 0) {
            log.warn("压力数值超出合法范围(0~1.6)，数据丢弃: {}={}", fieldName, press);
            return false;
        }
        return true;
    }

    /** 校验 AI 置信度 0~1 */
    public boolean validateConfidence(BigDecimal confidence) {
        if (confidence == null) {
            return true;
        }
        if (confidence.compareTo(BigDecimal.ZERO) < 0 || confidence.compareTo(CONFIDENCE_MAX) > 0) {
            log.warn("置信度超出合法范围(0~1)，数据丢弃: confidence={}", confidence);
            return false;
        }
        return true;
    }
}
