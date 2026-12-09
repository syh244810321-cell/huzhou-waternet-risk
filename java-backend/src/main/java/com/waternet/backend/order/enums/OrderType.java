package com.waternet.backend.order.enums;

/**
 * 抢修工单类型，对应 {@code repair_order.order_type}。
 *
 * <p>当前仅告警触发的应急建单，计划性维修由风险台账派单（P1-3）产生。</p>
 */
public enum OrderType {

    EMERGENCY("emergency", "应急抢修"),
    PLANNED("planned", "计划维修");

    private final String value;
    private final String label;

    OrderType(String value, String label) {
        this.value = value;
        this.label = label;
    }

    public String getValue() {
        return value;
    }

    public String getLabel() {
        return label;
    }

    public static String labelOf(String value) {
        if (value == null) {
            return null;
        }
        for (OrderType type : values()) {
            if (type.value.equals(value)) {
                return type.label;
            }
        }
        return value;
    }
}