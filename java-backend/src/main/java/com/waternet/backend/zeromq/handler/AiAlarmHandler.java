package com.waternet.backend.zeromq.handler;

import com.waternet.backend.zeromq.config.ZeroMqProperties;
import com.waternet.backend.zeromq.dto.message.AiAlarmMessage;
import com.waternet.backend.zeromq.enums.LeakEvidenceType;
import com.waternet.backend.zeromq.enums.LeakLevel;
import com.waternet.backend.zeromq.enums.ZmqMessageSource;
import com.waternet.backend.zeromq.protocol.ZmqMessageProtocol;
import com.waternet.backend.zeromq.service.MsgIdDedupService;
import com.waternet.backend.zeromq.service.RealtimeDashboardService;
import com.waternet.backend.zeromq.service.RepairOrderCreateService;
import com.waternet.backend.zeromq.service.ZmqMessageValidationService;
import com.waternet.backend.zeromq.util.ZmqJsonCodec;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * Python {@code AI_ALARM} 主题业务处理器。
 *
 * <p>解析 AI 漏损预警 JSON 消息，防重复后自动创建 {@code repair_order} 工单并推送看板。</p>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiAlarmHandler implements ZmqMessageHandler {

    private final ZeroMqProperties properties;
    private final ZmqJsonCodec jsonCodec;
    private final MsgIdDedupService dedupService;
    private final ZmqMessageValidationService validationService;
    private final RepairOrderCreateService repairOrderCreateService;
    private final RealtimeDashboardService dashboardService;

    @Override
    public String topic() {
        return properties.getTopic().getPythonAiAlarm();
    }

    @Override
    public void handle(String jsonBody) {
        AiAlarmMessage message = jsonCodec.parse(jsonBody, AiAlarmMessage.class, "AI_ALARM");
        if (message == null) {
            return;
        }

        if (!validateEnvelope(message)) {
            return;
        }

        if (validationService.validateDeviceAndZone(message.getDeviceId(), message.getZoneId()) == null) {
            return;
        }

        if (!LeakLevel.isValid(message.getLeakLevel())) {
            log.warn("leakLevel 值域非法(须为1~3)，数据丢弃: leakLevel={}", message.getLeakLevel());
            return;
        }

        if (StringUtils.hasText(message.getEvidenceType())
                && !LeakEvidenceType.isValid(message.getEvidenceType())) {
            log.warn("evidenceType 非法，数据丢弃: evidenceType={}", message.getEvidenceType());
            return;
        }

        if (!validationService.validateConfidence(message.getConfidence())) {
            return;
        }

        boolean orderCreated = repairOrderCreateService.createFromAiAlarm(message);
        dashboardService.publishAiAlarm(message, orderCreated);
    }

    private boolean validateEnvelope(AiAlarmMessage message) {
        if (!validationService.validateMsgId(message.getMsgId())) {
            return false;
        }
        if (!dedupService.tryAccept(message.getMsgId())) {
            return false;
        }
        if (!ZmqMessageProtocol.VERSION.equals(message.getVersion())) {
            log.warn("AI_ALARM 协议版本不支持，已丢弃: version={}", message.getVersion());
            return false;
        }
        if (!ZmqMessageSource.PYTHON.getCode().equalsIgnoreCase(message.getSource())) {
            log.warn("AI_ALARM 来源标识非法，已丢弃: source={}", message.getSource());
            return false;
        }
        if (!StringUtils.hasText(message.getAlarmDesc())) {
            log.warn("AI_ALARM 缺少 alarmDesc，判定为脏数据已丢弃: msgId={}", message.getMsgId());
            return false;
        }
        if (message.getAlarmTime() == null) {
            log.warn("AI_ALARM 缺少 alarmTime，判定为脏数据已丢弃: msgId={}", message.getMsgId());
            return false;
        }
        return true;
    }
}
