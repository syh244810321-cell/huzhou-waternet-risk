package com.waternet.backend.auth.security;

import com.waternet.backend.entity.SysUser;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;

import java.util.Collection;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Spring Security 用户主体，携带 RBAC 权限集合。
 */
public class UserPrincipal implements UserDetails {

    private final Integer userId;
    private final String username;
    private final String password;
    private final Short roleId;
    private final boolean enabled;
    private final boolean mustChangePwd;
    private final Set<String> permissions;
    private final String currentAccessJti;

    public UserPrincipal(SysUser user, Set<String> permissions, String currentAccessJti) {
        this.userId = user.getUserId();
        this.username = user.getUserName();
        this.password = user.getUserPwd();
        this.roleId = user.getUserRole();
        this.enabled = Boolean.TRUE.equals(user.getUserStatus());
        this.mustChangePwd = Boolean.TRUE.equals(user.getMustChangePwd());
        this.permissions = permissions;
        this.currentAccessJti = currentAccessJti;
    }

    public Integer getUserId() {
        return userId;
    }

    public Short getRoleId() {
        return roleId;
    }

    public boolean isMustChangePwd() {
        return mustChangePwd;
    }

    public Set<String> getPermissions() {
        return permissions;
    }

    public String getCurrentAccessJti() {
        return currentAccessJti;
    }

    @Override
    public Collection<? extends GrantedAuthority> getAuthorities() {
        return permissions.stream()
                .map(SimpleGrantedAuthority::new)
                .collect(Collectors.toSet());
    }

    @Override
    public String getPassword() {
        return password;
    }

    @Override
    public String getUsername() {
        return username;
    }

    @Override
    public boolean isAccountNonExpired() {
        return true;
    }

    @Override
    public boolean isAccountNonLocked() {
        return true;
    }

    @Override
    public boolean isCredentialsNonExpired() {
        return true;
    }

    @Override
    public boolean isEnabled() {
        return enabled;
    }

    public boolean hasPermission(String permissionCode) {
        return permissions.contains(permissionCode);
    }
}
