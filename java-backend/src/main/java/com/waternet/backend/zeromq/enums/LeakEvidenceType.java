package com.waternet.backend.zeromq.enums;

/**
 * Python AI 预警证据类型，对应 JSON 字段 {@code evidenceType}。
 */
public enum LeakEvidenceType {

    NIGHT_FLOW("NIGHT_FLOW", "夜间最小流量异常"),
    NOISE("NOISE", "声波噪声特征异常"),
    COMBINED("COMBINED", "多源证据融合研判");

    private final String code;
    private final String label;

    LeakEvidenceType(String code, String label) {
        this.code = code;
        this.label = label;
    }

    public String getCode() {
        return code;
    }

    public String getLabel() {
        return label;
    }

    public static boolean isValid(String code) {
        if (code == null || code.isBlank()) {
            return false;
        }
        for (LeakEvidenceType type : values()) {
            if (type.code.equalsIgnoreCase(code)) {
                return true;
            }
        }
        return false;
    }
}
