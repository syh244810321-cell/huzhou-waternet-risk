package com.waternet.backend.auth.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.auth.dto.request.AssignRoleRequest;
import com.waternet.backend.auth.dto.request.BatchAssignRoleRequest;
import com.waternet.backend.auth.dto.request.ResetPasswordRequest;
import com.waternet.backend.auth.dto.request.UserCreateRequest;
import com.waternet.backend.auth.dto.request.UserUpdateRequest;
import com.waternet.backend.auth.dto.response.UserInfoResponse;
import com.waternet.backend.auth.entity.SysRoleChangeLog;
import com.waternet.backend.auth.enums.RoleEffectMode;
import com.waternet.backend.auth.enums.UserRole;
import com.waternet.backend.auth.mapper.SysRoleChangeLogMapper;
import com.waternet.backend.auth.security.SecurityUtils;
import com.waternet.backend.auth.util.PasswordValidator;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.entity.SysUser;
import com.waternet.backend.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 用户管理服务：CRUD、密码重置、角色分配。
 */
@Service
@RequiredArgsConstructor
public class UserManageService {

    private final SysUserMapper sysUserMapper;
    private final SysRoleChangeLogMapper roleChangeLogMapper;
    private final PasswordEncoder passwordEncoder;
    private final RbacService rbacService;
    private final TokenSessionService tokenSessionService;

    public List<UserInfoResponse> listUsers() {
        return sysUserMapper.selectList(new LambdaQueryWrapper<SysUser>()
                        .eq(SysUser::getIsDelete, false)
                        .orderByDesc(SysUser::getCreateTime))
                .stream()
                .map(rbacService::buildUserInfo)
                .collect(Collectors.toList());
    }

    public UserInfoResponse getUser(Integer userId) {
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null || Boolean.TRUE.equals(user.getIsDelete())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        return rbacService.buildUserInfo(user);
    }

    @Transactional
    public UserInfoResponse createUser(UserCreateRequest request) {
        if (!PasswordValidator.isValid(request.getPassword())) {
            throw new BusinessException(ErrorCode.PASSWORD_FORMAT_INVALID);
        }
        validateRole(request.getRoleId());

        Long exists = sysUserMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUserName, request.getUsername())
                .eq(SysUser::getIsDelete, false));
        if (exists > 0) {
            throw new BusinessException(ErrorCode.USER_EXISTS);
        }

        SysUser user = new SysUser();
        user.setUserName(request.getUsername());
        user.setUserPwd(passwordEncoder.encode(request.getPassword()));
        user.setUserRole(request.getRoleId());
        user.setPhone(request.getPhone());
        user.setUserStatus(true);
        user.setIsDelete(false);
        user.setLoginErrorCount((short) 0);
        user.setMustChangePwd(false);
        user.setCreateTime(LocalDateTime.now());
        sysUserMapper.insert(user);
        return rbacService.buildUserInfo(user);
    }

    @Transactional
    public UserInfoResponse updateUser(Integer userId, UserUpdateRequest request) {
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null || Boolean.TRUE.equals(user.getIsDelete())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        if (request.getPhone() != null) {
            user.setPhone(request.getPhone());
        }
        if (request.getUserStatus() != null) {
            user.setUserStatus(request.getUserStatus());
        }
        sysUserMapper.updateById(user);
        return rbacService.buildUserInfo(user);
    }

    @Transactional
    public void deleteUser(Integer userId) {
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null || Boolean.TRUE.equals(user.getIsDelete())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        // 禁止删除当前登录账号，避免管理员误操作导致无法管理系统
        if (userId.equals(SecurityUtils.currentUserId())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "不能删除当前登录账号");
        }
        // 保留至少一名超级管理员
        if (UserRole.SUPER_ADMIN.getId() == user.getUserRole()
                && countActiveAdmins() <= 1) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "系统须保留至少一名超级管理员");
        }
        sysUserMapper.deleteById(userId);
        tokenSessionService.invalidateUserSessions(userId);
    }

    /**
     * 管理员重置密码，重置后用户下次登录须强制修改密码。
     */
    @Transactional
    public void resetPassword(Integer userId, ResetPasswordRequest request) {
        if (!PasswordValidator.isValid(request.getNewPassword())) {
            throw new BusinessException(ErrorCode.PASSWORD_FORMAT_INVALID);
        }
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null || Boolean.TRUE.equals(user.getIsDelete())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        user.setUserPwd(passwordEncoder.encode(request.getNewPassword()));
        user.setMustChangePwd(true);
        user.setLoginErrorCount((short) 0);
        user.setLockEndTime(null);
        sysUserMapper.updateById(user);
        tokenSessionService.invalidateUserSessions(userId);
    }

    /**
     * 为用户分配角色（单用户仅一个角色），支持即时/下次登录生效。
     */
    @Transactional
    public void assignRole(Integer userId, AssignRoleRequest request) {
        validateRole(request.getRoleId());
        validateEffectMode(request.getEffectMode());
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null || Boolean.TRUE.equals(user.getIsDelete())) {
            throw new BusinessException(ErrorCode.NOT_FOUND);
        }
        assertAdminDemotionAllowed(userId, user.getUserRole(), request.getRoleId());
        applyRoleChange(user, request.getRoleId(), request.getEffectMode());
    }

    /**
     * 批量为用户分配同一角色，逐条记录审计日志。
     */
    @Transactional
    public void batchAssignRole(BatchAssignRoleRequest request) {
        validateRole(request.getRoleId());
        validateEffectMode(request.getEffectMode());
        for (Integer userId : request.getUserIds()) {
            SysUser user = sysUserMapper.selectById(userId);
            if (user == null || Boolean.TRUE.equals(user.getIsDelete())) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "用户不存在: " + userId);
            }
            assertAdminDemotionAllowed(userId, user.getUserRole(), request.getRoleId());
            applyRoleChange(user, request.getRoleId(), request.getEffectMode());
        }
    }

    private void applyRoleChange(SysUser user, Short newRole, Short effectMode) {
        Short oldRole = user.getUserRole();
        if (oldRole.equals(newRole) && user.getPendingRole() == null) {
            return;
        }

        SysRoleChangeLog log = new SysRoleChangeLog();
        log.setUserId(user.getUserId());
        log.setOldRole(oldRole);
        log.setNewRole(newRole);
        log.setOperatorId(SecurityUtils.currentUserId());
        log.setEffectMode(effectMode);
        log.setChangeTime(LocalDateTime.now());
        roleChangeLogMapper.insert(log);

        if (effectMode == RoleEffectMode.IMMEDIATE.getValue()) {
            user.setUserRole(newRole);
            user.setPendingRole(null);
            sysUserMapper.updateById(user);
            tokenSessionService.invalidateUserSessions(user.getUserId());
        } else {
            user.setPendingRole(newRole);
            sysUserMapper.updateById(user);
        }
    }

    /** 防止将最后一名超级管理员降级为普通用户 */
    private void assertAdminDemotionAllowed(Integer userId, Short currentRole, Short newRole) {
        if (UserRole.SUPER_ADMIN.getId() == currentRole
                && UserRole.SUPER_ADMIN.getId() != newRole
                && countActiveAdmins() <= 1
                && userId.equals(findSingleAdminUserId())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "不能降级最后一名超级管理员");
        }
    }

    private long countActiveAdmins() {
        return sysUserMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUserRole, UserRole.SUPER_ADMIN.getId())
                .eq(SysUser::getIsDelete, false)
                .eq(SysUser::getUserStatus, true));
    }

    private Integer findSingleAdminUserId() {
        return sysUserMapper.selectList(new LambdaQueryWrapper<SysUser>()
                        .eq(SysUser::getUserRole, UserRole.SUPER_ADMIN.getId())
                        .eq(SysUser::getIsDelete, false)
                        .eq(SysUser::getUserStatus, true)
                        .last("LIMIT 1"))
                .stream()
                .findFirst()
                .map(SysUser::getUserId)
                .orElse(null);
    }

    private void validateEffectMode(Short effectMode) {
        if (effectMode != RoleEffectMode.IMMEDIATE.getValue()
                && effectMode != RoleEffectMode.NEXT_LOGIN.getValue()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "无效的生效方式，须为 1（即时）或 2（下次登录）");
        }
    }

    private void validateRole(Short roleId) {
        try {
            UserRole.fromId(roleId);
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "无效的角色ID");
        }
    }
}
