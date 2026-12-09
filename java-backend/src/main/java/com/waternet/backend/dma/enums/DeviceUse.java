package com.waternet.backend.dma.enums;

/**
 * 管网设备的用途分类，对应 pipe_device.device_use 值域 0~2。
 * <ul>
 *   <li>{@link #GENERAL}  - 通用/未分类（默认值）</li>
 *   <li>{@link #INFLOW}   - 分区进水监测设备（安装在 DMA 入口，计量进水量）</li>
 *   <li>{@link #TERMINAL} - 用水终端计量设备（远传水表，计量售水量）</li>
 * </ul>
 */
public enum DeviceUse {

    GENERAL((short) 0, "通用/未分类"),
    INFLOW((short) 1, "进水监测"),
    TERMINAL((short) 2, "用水终端");

    private final short value;
    private final String label;

    DeviceUse(short value, String label) {
        this.value = value;
        this.label = label;
    }

    public short getValue() {
        return value;
    }

    public String getLabel() {
        return label;
    }

    /**
     * 根据数值解析枚举实例。
     *
     * @param value 数据库存储的 device_use 整数值
     * @return 对应枚举常量
     * @throws IllegalArgumentException 未知值
     */
    public static DeviceUse fromValue(short value) {
        for (DeviceUse use : values()) {
            if (use.value == value) {
                return use;
            }
        }
        throw new IllegalArgumentException("未知设备用途类型: " + value);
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
