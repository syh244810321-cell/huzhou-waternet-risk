package com.waternet.backend.device.enums;

/**
 * 管网设备类型，对应 pipe_device.device_type 值域 1~4。
 */
public enum DeviceType {

    PRESSURE_METER((short) 1, "压力计"),
    NOISE_RECORDER((short) 2, "噪声记录仪"),
    MOTORIZED_VALVE((short) 3, "电动阀门"),
    ELECTROMAGNETIC_FLOWMETER((short) 4, "电磁流量计");

    private final short value;
    private final String label;

    DeviceType(short value, String label) {
        this.value = value;
        this.label = label;
    }

    public short getValue() {
        return value;
    }

    public String getLabel() {
        return label;
    }

    public static DeviceType fromValue(short value) {
        for (DeviceType type : values()) {
            if (type.value == value) {
                return type;
            }
        }
        throw new IllegalArgumentException("未知设备类型: " + value);
    }

    public static boolean isValid(Short value) {
        if (value == null) {
            return false;
        }
        try {
            fromValue(value);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }
}
