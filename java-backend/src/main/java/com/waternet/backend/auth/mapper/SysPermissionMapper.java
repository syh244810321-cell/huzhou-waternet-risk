package com.waternet.backend.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.waternet.backend.auth.entity.SysPermission;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

public interface SysPermissionMapper extends BaseMapper<SysPermission> {

    /** 查询角色及其父角色继承的全部权限编码（排除已软删除记录） */
    @Select("""
            SELECT DISTINCT p.permission_code
            FROM sys_permission p
            JOIN sys_role_permission rp ON p.permission_id = rp.permission_id
            JOIN sys_role r ON rp.role_id = r.role_id
            WHERE p.is_delete = FALSE
              AND r.is_delete = FALSE
              AND (rp.role_id = #{roleId}
                   OR rp.role_id = (SELECT parent_role_id FROM sys_role
                                    WHERE role_id = #{roleId} AND is_delete = FALSE))
            """)
    List<String> selectPermissionCodesByRole(@Param("roleId") Short roleId);

    /** 查询角色及其父角色继承的全部权限明细（去重） */
    @Select("""
            SELECT DISTINCT ON (p.permission_id) p.*
            FROM sys_permission p
            JOIN sys_role_permission rp ON p.permission_id = rp.permission_id
            JOIN sys_role r ON rp.role_id = r.role_id
            WHERE p.is_delete = FALSE
              AND r.is_delete = FALSE
              AND (rp.role_id = #{roleId}
                   OR rp.role_id = (SELECT parent_role_id FROM sys_role
                                    WHERE role_id = #{roleId} AND is_delete = FALSE))
            ORDER BY p.permission_id, p.sort_order
            """)
    List<SysPermission> selectPermissionsByRole(@Param("roleId") Short roleId);
}
