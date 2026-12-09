package com.waternet.backend.iot.config;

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
 * 为已初始化 RBAC 的数据库补充 IoT 模块权限（幂等 upsert）。
 */
@Slf4j
@Component
@Order(21)
@RequiredArgsConstructor
public class IotPermissionSeeder implements CommandLineRunner {

    private final SysPermissionMapper permissionMapper;
    private final SysRolePermissionMapper rolePermissionMapper;

    @Override
    public void run(String... args) {
        Integer statusPermId = upsertApiPerm("api:iot:status", "IoT接入状态", "/api/iot/status", 120);
        Integer reloadPermId = upsertApiPerm("api:iot:reload", "IoT设备表刷新", "/api/iot/reload-devices", 121);
        Integer timeseriesPermId = upsertApiPerm("api:iot:timeseries", "IoT时序曲线", "/api/iot/timeseries", 122);

        linkIfAbsent(UserRole.NORMAL_USER.getId(), statusPermId);
        linkIfAbsent(UserRole.NORMAL_USER.getId(), timeseriesPermId);
        linkIfAbsent(UserRole.SUPER_ADMIN.getId(), statusPermId);
        linkIfAbsent(UserRole.SUPER_ADMIN.getId(), reloadPermId);
        linkIfAbsent(UserRole.SUPER_ADMIN.getId(), timeseriesPermId);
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
        log.info("IoT 权限已补充: {}", code);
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
