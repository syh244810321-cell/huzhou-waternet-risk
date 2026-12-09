package com.waternet.backend.auth.service;

import com.waternet.backend.auth.dto.response.PermissionTreeNode;
import com.waternet.backend.auth.dto.response.UserInfoResponse;
import com.waternet.backend.auth.entity.SysPermission;
import com.waternet.backend.auth.entity.SysRole;
import com.waternet.backend.auth.enums.PermissionType;
import com.waternet.backend.auth.enums.UserRole;
import com.waternet.backend.auth.mapper.SysPermissionMapper;
import com.waternet.backend.auth.mapper.SysRoleMapper;
import com.waternet.backend.entity.SysUser;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * RBAC 权限查询与菜单树构建。
 */
@Service
@RequiredArgsConstructor
public class RbacService {

    private final SysPermissionMapper permissionMapper;
    private final SysRoleMapper roleMapper;

    public List<String> getPermissionCodes(Short roleId) {
        return permissionMapper.selectPermissionCodesByRole(roleId);
    }

    public UserInfoResponse buildUserInfo(SysUser user) {
        SysRole role = roleMapper.selectById(user.getUserRole());
        List<String> permissions = getPermissionCodes(user.getUserRole());
        List<SysPermission> allPerms = permissionMapper.selectPermissionsByRole(user.getUserRole());

        return UserInfoResponse.builder()
                .userId(user.getUserId())
                .username(user.getUserName())
                .roleId(user.getUserRole())
                .roleName(role != null ? role.getRoleName() : UserRole.fromId(user.getUserRole()).getName())
                .phone(user.getPhone())
                .userStatus(user.getUserStatus())
                .mustChangePwd(Boolean.TRUE.equals(user.getMustChangePwd()))
                .pendingRole(user.getPendingRole())
                .createTime(user.getCreateTime())
                .permissions(permissions)
                .menus(buildPermissionTree(allPerms))
                .build();
    }

    /**
     * 将扁平权限列表构建为树形结构，供前端路由守卫使用。
     */
    public List<PermissionTreeNode> buildPermissionTree(List<SysPermission> permissions) {
        Map<Integer, PermissionTreeNode> nodeMap = new HashMap<>();
        for (SysPermission perm : permissions) {
            nodeMap.put(perm.getPermissionId(), PermissionTreeNode.builder()
                    .id(perm.getPermissionId())
                    .code(perm.getPermissionCode())
                    .name(perm.getPermissionName())
                    .type(perm.getPermissionType())
                    .routePath(perm.getRoutePath())
                    .apiPath(perm.getApiPath())
                    .children(new ArrayList<>())
                    .build());
        }

        List<PermissionTreeNode> roots = new ArrayList<>();
        for (SysPermission perm : permissions) {
            PermissionTreeNode node = nodeMap.get(perm.getPermissionId());
            if (perm.getParentId() == null || !nodeMap.containsKey(perm.getParentId())) {
                roots.add(node);
            } else {
                nodeMap.get(perm.getParentId()).getChildren().add(node);
            }
        }
        roots.sort(Comparator.comparing(PermissionTreeNode::getId));
        return roots;
    }

    public List<PermissionTreeNode> getMenuTreeForRole(Short roleId) {
        List<SysPermission> permissions = permissionMapper.selectPermissionsByRole(roleId).stream()
                .filter(p -> p.getPermissionType() == PermissionType.MENU.getValue()
                        || p.getPermissionType() == PermissionType.BUTTON.getValue())
                .collect(Collectors.toList());
        return buildPermissionTree(permissions);
    }
}
