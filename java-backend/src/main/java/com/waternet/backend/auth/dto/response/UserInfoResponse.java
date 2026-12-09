package com.waternet.backend.auth.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 用户信息响应，含 RBAC 权限与菜单树，供前端路由守卫与按钮显隐。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class UserInfoResponse {

    private Integer userId;

    private String username;

    private Short roleId;

    private String roleName;

    private String phone;

    private Boolean userStatus;

    /** 管理员重置密码后须强制改密 */
    private Boolean mustChangePwd;

    /** 待生效角色（下次登录时应用），非空表示角色变更尚未生效 */
    private Short pendingRole;

    private LocalDateTime createTime;

    /** 扁平权限编码列表，供按钮级鉴权 */
    private List<String> permissions;

    /** 菜单/按钮权限树，供前端动态路由 */
    private List<PermissionTreeNode> menus;
}
