package com.waternet.backend.auth.enums;

/**
 * 系统内置角色，与 sys_user.user_role / sys_role.role_id 对应。
 */
public enum UserRole {

    SUPER_ADMIN((short) 0, "SUPER_ADMIN", "超级管理员"),
    NORMAL_USER((short) 1, "NORMAL_USER", "普通用户"),
    RISK_VIEWER((short) 2, "RISK_VIEWER", "风险审阅员"),
    DISPATCHER((short) 3, "DISPATCHER", "巡检调度员");

    private final short id;
    private final String code;
    private final String name;

    UserRole(short id, String code, String name) {
        this.id = id;
        this.code = code;
        this.name = name;
    }

    public short getId() {
        return id;
    }

    public String getCode() {
        return code;
    }

    public String getName() {
        return name;
    }

    public static UserRole fromId(short id) {
        for (UserRole role : values()) {
            if (role.id == id) {
                return role;
            }
        }
        throw new IllegalArgumentException("未知角色: " + id);
    }
}
