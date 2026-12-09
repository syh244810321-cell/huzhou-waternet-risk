package com.waternet.backend.order.photo.enums;

/**
 * 工单现场照片阶段。
 */
public enum PhotoStage {

    BEFORE("到场照"),
    AFTER("完工照");

    private final String label;

    PhotoStage(String label) {
        this.label = label;
    }

    public String getLabel() {
        return label;
    }

    public static PhotoStage parse(String value) {
        if (value == null) {
            throw new IllegalArgumentException("照片阶段不能为空");
        }
        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("照片阶段只能是 BEFORE 或 AFTER");
        }
    }
}
