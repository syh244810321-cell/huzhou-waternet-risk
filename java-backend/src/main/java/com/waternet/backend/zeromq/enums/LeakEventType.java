package com.waternet.backend.zeromq.enums;

import java.util.Locale;

/**
 * Python 算法输出的事件类型，对应 {@code repair_order.event_type}。
 *
 * <p>GRADUAL=渐进渗漏（暗漏，流量/压力缓慢偏移），BURST=突发爆管（一个窗口内跳变）。</p>
 */
public enum LeakEventType {

    GRADUAL("GRADUAL", "渐进渗漏"),
    BURST("BURST", "突发爆管"),
    UNKNOWN("UNKNOWN", "未定性");

    private final String code;
    private final String label;

    LeakEventType(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String getCode() {
        return code;
    }

    public String getLabel() {
        return label;
    }

    /**
     * 归一化算法下发的取值。
     *
     * <p>{@code event_type} 上有 CHECK 约束，直接写入算法的原始字符串会让一个未知取值
     * 把整张工单的 insert 顶掉；这里收敛到值域内，宁可丢掉分类也不丢工单。</p>
     *
     * @return 规范 code；入参为空时返回 {@code null}
     */
    public static String normalizeCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        for (LeakEventType type : values()) {
            if (type.code.equals(value)) {
                return type.code;
            }
        }
        return UNKNOWN.code;
    }

    /**
     * @return 中文标签；入参为空或值域外时返回 {@code null}
     */
    public static String labelOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim().toUpperCase(Locale.ROOT);
        for (LeakEventType type : values()) {
            if (type.code.equals(value)) {
                return type.label;
            }
        }
        return null;
    }
}
