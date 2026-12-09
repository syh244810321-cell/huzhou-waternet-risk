package com.waternet.backend.zeromq.enums;

/**
 * 漏损等级，对应 {@code repair_order.leak_level} 业务值域。
 *
 * <p>1=一般 2=较重 3=严重，与工单优先级联动。</p>
 */
public enum LeakLevel {

    LOW((short) 1, "一般"),
    MEDIUM((short) 2, "较重"),
    HIGH((short) 3, "严重");

    private final short value;
    private final String label;

    LeakLevel(short value, String label) {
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
        for (LeakLevel level : values()) {
            if (level.value == value) {
                return true;
            }
        }
        return false;
    }
}
