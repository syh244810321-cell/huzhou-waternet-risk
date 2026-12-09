package com.waternet.backend.iot.enums;

/**
 * 物联网数据来源编码，对应 {@code device_flow_press.data_source} 字段。
 */
public enum IotDataSource {

    MQTT((short) 1, "MQTT 无线接入"),
    MODBUS_TCP((short) 2, "Modbus TCP 有线接入");

    private final short value;
    private final String label;

    IotDataSource(short value, String label) {
        this.value = value;
        this.label = label;
    }

    public short getValue() {
        return value;
    }

    public String getLabel() {
        return label;
    }

    public static boolean isValid(Short value) {
        if (value == null) {
            return false;
        }
        for (IotDataSource source : values()) {
            if (source.value == value) {
                return true;
            }
        }
        return false;
    }
}
