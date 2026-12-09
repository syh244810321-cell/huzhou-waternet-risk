package com.waternet.backend.auth.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.auth.dto.request.RolePermissionRequest;
import com.waternet.backend.auth.dto.response.RoleResponse;
import com.waternet.backend.auth.entity.SysRole;
import com.waternet.backend.auth.entity.SysRolePermission;
import com.waternet.backend.auth.mapper.SysPermissionMapper;
import com.waternet.backend.auth.mapper.SysRoleMapper;
import com.waternet.backend.auth.mapper.SysRolePermissionMapper;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.entity.SysUser;
import com.waternet.backend.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 角色管理服务：角色查询、权限批量分配。
 */
@Service
@RequiredArgsConstructor
public class RoleManageService {

    private final SysRoleMapper roleMapper;
    private final SysRolePermissionMapper rolePermissionMapper;
    private final SysPermissionMapper permissionMapper;
    private final SysUserMapper sysUserMapper;
    private final TokenSessionService tokenSessionService;

    public List<RoleResponse> listRoles() {
        return roleMapper.selectList(new LambdaQueryWrapper<SysRole>()
                        .eq(SysRole::getIsDelete, false)
                        .orderByAsc(SysRole::getRoleId))
                .stream()
                .map(this::toResponse)
                .collect(Collectors.toList());
    }

    public List<Integer> getRolePermissionIds(Short roleId) {
        return rolePermissionMapper.selectList(new LambdaQueryWrapper<SysRolePermission>()
                        .eq(SysRolePermission::getRoleId, roleId))
                .stream()
                .map(SysRolePermission::getPermissionId)
                .collect(Collectors.toList());
    }

    /**
     * 批量为角色分配权限（先清空再写入）。
     */
    @Transactional
    public void assignPermissions(Short roleId, RolePermissionRequest request) {
        SysRole role = roleMapper.selectById(roleId);
        if (role == null || Boolean.TRUE.equals(role.getIsDelete())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }

        rolePermissionMapper.deleteByRoleId(roleId);
        for (Integer permissionId : request.getPermissionIds()) {
            if (permissionMapper.selectById(permissionId) == null) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "权限不存在: " + permissionId);
            }
            SysRolePermission rp = new SysRolePermission();
            rp.setRoleId(roleId);
            rp.setPermissionId(permissionId);
            rolePermissionMapper.insert(rp);
        }
        // 权限变更后强制相关用户重新登录，确保新权限即时生效
        invalidateSessionsForRole(roleId);
    }

    private void invalidateSessionsForRole(Short roleId) {
        List<SysUser> users = sysUserMapper.selectList(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUserRole, roleId)
                .eq(SysUser::getIsDelete, false));
        for (SysUser user : users) {
            tokenSessionService.invalidateUserSessions(user.getUserId());
        }
    }

    private RoleResponse toResponse(SysRole role) {
        return RoleResponse.builder()
                .roleId(role.getRoleId())
                .roleCode(role.getRoleCode())
                .roleName(role.getRoleName())
                .parentRoleId(role.getParentRoleId())
                .roleRemark(role.getRoleRemark())
                .build();
    }
}
