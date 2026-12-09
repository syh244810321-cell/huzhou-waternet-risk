package com.waternet.backend.device.dto.response;

import lombok.AllArgsConstructor;
import lombok.Data;

/**
 * MQTT 接入标识唯一性校验结果。
 */
@Data
@AllArgsConstructor
public class MqttClientidCheckResponse {

    /** true 表示标识可用（未被占用） */
    private boolean available;
}
