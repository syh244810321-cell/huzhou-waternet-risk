package com.waternet.backend.order.enums;

/**
 * 抢修工单状态，对应 {@code repair_order.order_status} 值域 0~2。
 */
public enum OrderStatus {

    PENDING((short) 0, "待处理"),
    IN_PROGRESS((short) 1, "处理中"),
    COMPLETED((short) 2, "已完成");

    private final short value;
    private final String label;

    OrderStatus(short value, String label) {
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
        for (OrderStatus status : values()) {
            if (status.value == value) {
                return true;
            }
        }
        return false;
    }

    public static String labelOf(Short value) {
        if (value == null) {
            return null;
        }
        for (OrderStatus status : values()) {
            if (status.value == value) {
                return status.label;
            }
        }
        return "未知状态";
    }
}
