package com.waternet.backend.auth.enums;

/**
 * 权限维度：菜单、按钮、接口、数据。
 */
public enum PermissionType {

    MENU((short) 1, "菜单"),
    BUTTON((short) 2, "按钮"),
    API((short) 3, "接口"),
    DATA((short) 4, "数据");

    private final short value;
    private final String label;

    PermissionType(short value, String label) {
        this.value = value;
        this.label = label;
    }

    public short getValue() {
        return value;
    }

    public String getLabel() {
        return label;
    }

    public static PermissionType fromValue(short value) {
        for (PermissionType type : values()) {
            if (type.value == value) {
                return type;
            }
        }
        throw new IllegalArgumentException("未知权限类型: " + value);
    }
}
