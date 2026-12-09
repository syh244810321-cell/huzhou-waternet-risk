package com.waternet.backend.order.config;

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
 * 为已初始化 RBAC 的数据库补充工单写操作 API 权限（幂等）。
 */
@Slf4j
@Component
@Order(24)
@RequiredArgsConstructor
public class OrderPermissionSeeder implements CommandLineRunner {

    private final SysPermissionMapper permissionMapper;
    private final SysRolePermissionMapper rolePermissionMapper;

    @Override
    public void run(String... args) {
        Integer assignPermId = upsertApiPerm(
                "api:order:assign", "工单指派", "/api/order/*/assign", 115);
        Integer statusPermId = upsertApiPerm(
                "api:order:update-status", "工单状态更新", "/api/order/*/status", 116);
        Integer photoViewPermId = upsertApiPerm(
                "api:order:photo-view", "查看现场照片", "/api/order/*/photos", 117);
        Integer photoUploadPermId = upsertApiPerm(
                "api:order:photo-upload", "上传现场照片", "/api/order/*/photos", 118);
        Integer photoDeletePermId = upsertApiPerm(
                "api:order:photo-delete", "删除现场照片", "/api/order/*/photos/*", 119);

        linkIfAbsent(UserRole.SUPER_ADMIN.getId(), assignPermId);
        linkIfAbsent(UserRole.SUPER_ADMIN.getId(), statusPermId);
        linkIfAbsent(UserRole.SUPER_ADMIN.getId(), photoViewPermId);
        linkIfAbsent(UserRole.SUPER_ADMIN.getId(), photoUploadPermId);
        linkIfAbsent(UserRole.SUPER_ADMIN.getId(), photoDeletePermId);
        linkIfAbsent(UserRole.NORMAL_USER.getId(), statusPermId);
        linkIfAbsent(UserRole.NORMAL_USER.getId(), photoViewPermId);
        linkIfAbsent(UserRole.NORMAL_USER.getId(), photoUploadPermId);
        linkIfAbsent(UserRole.NORMAL_USER.getId(), photoDeletePermId);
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
        log.info("工单写操作权限已补充: {}", code);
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
