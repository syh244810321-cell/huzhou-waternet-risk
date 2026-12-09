package com.waternet.backend.auth.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.entity.SysUser;
import com.waternet.backend.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 按 ID 加载有效用户，供认证链路复用。
 */
@Component
@RequiredArgsConstructor
public class AuthUserLoader {

    private final SysUserMapper sysUserMapper;

    public SysUser loadActiveUser(Integer userId) {
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null || Boolean.TRUE.equals(user.getIsDelete())) {
            throw new BusinessException(ErrorCode.UNAUTHORIZED);
        }
        if (!Boolean.TRUE.equals(user.getUserStatus())) {
            throw new BusinessException(ErrorCode.USER_DISABLED);
        }
        return user;
    }

    public SysUser loadByUsername(String username) {
        SysUser user = sysUserMapper.selectOne(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUserName, username)
                .eq(SysUser::getIsDelete, false));
        if (user == null) {
            throw new BusinessException(ErrorCode.LOGIN_FAILED);
        }
        return user;
    }
}
