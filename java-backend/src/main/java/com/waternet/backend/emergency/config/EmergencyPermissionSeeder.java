package com.waternet.backend.emergency.config;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.auth.entity.SysPermission;
import com.waternet.backend.auth.entity.SysRolePermission;
import com.waternet.backend.auth.enums.PermissionType;
import com.waternet.backend.auth.enums.UserRole;
import com.waternet.backend.auth.mapper.SysPermissionMapper;
import com.waternet.backend.auth.mapper.SysRolePermissionMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 为已初始化 RBAC 的数据库补充应急调度 API 权限（幂等）。
 */
@Slf4j
@Component
@Order(22)
@RequiredArgsConstructor
public class EmergencyPermissionSeeder implements CommandLineRunner {

    private final SysPermissionMapper permissionMapper;
    private final SysRolePermissionMapper rolePermissionMapper;

    @Override
    public void run(String... args) {
        Integer simulatePermId = upsertApiPerm(
                "api:emergency:simulate", "爆管停水推演", "/api/emergency/simulate", 130);

        linkIfAbsent(UserRole.NORMAL_USER.getId(), simulatePermId);
        linkIfAbsent(UserRole.SUPER_ADMIN.getId(), simulatePermId);
    }

    private Integer upsertApiPerm(String code, String name, String apiPath, int sort) {
        SysPermission existing = permissionMapper.selectOne(new LambdaQueryWrapper<SysPermission>()
                .eq(SysPermission::getPermissionCode, code));
        if (existing != null) {
            return existing.getPermissionId();
        }

        SysPermission perm = new SysPermission();
        perm.setPermissionCode(code);
        perm.setPermissionName(name);
        perm.setPermissionType(PermissionType.API.getValue());
        perm.setApiPath(apiPath);
        perm.setSortOrder(sort);
        perm.setIsDelete(false);
        permissionMapper.insert(perm);
        log.info("应急调度权限已补充: {}", code);
        return perm.getPermissionId();
    }

    private void linkIfAbsent(short roleId, Integer permId) {
        if (permId == null) {
            return;
        }
        Long count = rolePermissionMapper.selectCount(new LambdaQueryWrapper<SysRolePermission>()
                .eq(SysRolePermission::getRoleId, roleId)
                .eq(SysRolePermission::getPermissionId, permId));
        if (count > 0) {
            return;
        }
        SysRolePermission rp = new SysRolePermission();
        rp.setRoleId(roleId);
        rp.setPermissionId(permId);
        rolePermissionMapper.insert(rp);
    }
}
