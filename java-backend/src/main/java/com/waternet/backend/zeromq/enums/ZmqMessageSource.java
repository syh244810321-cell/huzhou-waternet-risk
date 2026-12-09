package com.waternet.backend.zeromq.enums;

/**
 * 跨语言消息来源标识，对应 JSON 字段 {@code source}。
 */
public enum ZmqMessageSource {

    PYTHON("PYTHON", "Python AI 研判模块");

    private final String code;
    private final String label;

    ZmqMessageSource(String code, String label) {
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
        for (ZmqMessageSource source : values()) {
            if (source.code.equalsIgnoreCase(code)) {
                return true;
            }
        }
        return false;
    }
}
