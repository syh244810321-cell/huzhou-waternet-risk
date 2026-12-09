package com.waternet.backend.auth.enums;

/**
 * 角色变更生效时机。
 */
public enum RoleEffectMode {

    IMMEDIATE((short) 1, "即时生效"),
    NEXT_LOGIN((short) 2, "下次登录生效");

    private final short value;
    private final String label;

    RoleEffectMode(short value, String label) {
        this.value = value;
        this.label = label;
    }

    public short getValue() {
        return value;
    }

    public String getLabel() {
        return label;
    }
}
