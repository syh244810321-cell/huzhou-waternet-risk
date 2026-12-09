package com.waternet.backend.gis.config;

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

/** GIS 一张图 API 权限种子（幂等）。 */
@Slf4j
@Component
@Order(24)
@RequiredArgsConstructor
public class GisPermissionSeeder implements CommandLineRunner {

    private final SysPermissionMapper permissionMapper;
    private final SysRolePermissionMapper rolePermissionMapper;

    @Override
    public void run(String... args) {
        Integer overviewPermId = upsertApiPerm("api:gis:overview", "管网一张图", "/api/gis/overview", 131);
        Integer activePermId = upsertApiPerm("api:emergency:active", "应急态势查询", "/api/emergency/active", 132);
        Integer editPermId = upsertApiPerm("api:gis:edit", "管段几何编辑", "/api/gis/pipes/*/geometry", 133);
        Integer zmqStatusPermId = linkExistingPerm("api:zmq:status");

        for (short roleId : new short[]{UserRole.NORMAL_USER.getId(), UserRole.SUPER_ADMIN.getId()}) {
            linkIfAbsent(roleId, overviewPermId);
            linkIfAbsent(roleId, activePermId);
            linkIfAbsent(roleId, zmqStatusPermId);
        }
        // 几何编辑与只读看图分开授权：仅超级管理员可改线
        linkIfAbsent(UserRole.SUPER_ADMIN.getId(), editPermId);
    }

    private Integer linkExistingPerm(String code) {
        SysPermission existing = permissionMapper.selectOne(new LambdaQueryWrapper<SysPermission>()
                .eq(SysPermission::getPermissionCode, code));
        return existing != null ? existing.getPermissionId() : null;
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
        log.info("GIS 权限已补充: {}", code);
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
