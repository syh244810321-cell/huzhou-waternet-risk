package com.waternet.backend.auth.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 角色-权限关联表，多对多关系的中间实体。
 */
@Data
@TableName("sys_role_permission")
public class SysRolePermission {

    private Short roleId;

    private Integer permissionId;
}
