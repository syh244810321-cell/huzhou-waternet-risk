package com.waternet.backend.auth.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.auth.dto.response.PermissionTreeNode;
import com.waternet.backend.auth.entity.SysPermission;
import com.waternet.backend.auth.mapper.SysPermissionMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 权限查询服务。
 */
@Service
@RequiredArgsConstructor
public class PermissionManageService {

    private final SysPermissionMapper permissionMapper;
    private final RbacService rbacService;

    public List<PermissionTreeNode> listAllPermissions() {
        List<SysPermission> permissions = permissionMapper.selectList(
                new LambdaQueryWrapper<SysPermission>()
                        .eq(SysPermission::getIsDelete, false)
                        .orderByAsc(SysPermission::getSortOrder));
        return rbacService.buildPermissionTree(permissions);
    }
}
