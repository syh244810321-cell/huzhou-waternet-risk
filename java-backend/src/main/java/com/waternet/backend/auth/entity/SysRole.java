package com.waternet.backend.auth.entity;

import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 系统角色实体，对应 sys_role 表，支持通过 parent_role_id 继承父角色权限。
 */
@Data
@TableName("sys_role")
public class SysRole {

    @TableId("role_id")
    private Short roleId;

    private String roleCode;

    private String roleName;

    /** 父角色，用于权限继承 */
    private Short parentRoleId;

    private String roleRemark;

    @TableLogic
    private Boolean isDelete;
}
