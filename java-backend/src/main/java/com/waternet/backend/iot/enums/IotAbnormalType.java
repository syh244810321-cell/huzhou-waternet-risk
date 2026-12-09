package com.waternet.backend.iot.enums;

/**
 * IoT 原始读数异常类型（看板预警展示用）。
 */
public enum IotAbnormalType {

    NONE("NONE"),
    PRESS_LOW("PRESS_LOW"),
    PRESS_HIGH("PRESS_HIGH"),
    FLOW_SPIKE("FLOW_SPIKE"),
    NOISE_HIGH("NOISE_HIGH");

    private final String code;

    IotAbnormalType(String code) {
        this.code = code;
    }

    public String getCode() {
        return code;
    }
}
