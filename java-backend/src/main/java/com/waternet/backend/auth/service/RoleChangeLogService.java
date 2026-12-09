package com.waternet.backend.auth.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.auth.dto.response.RoleChangeLogResponse;
import com.waternet.backend.auth.entity.SysRoleChangeLog;
import com.waternet.backend.auth.enums.UserRole;
import com.waternet.backend.auth.mapper.SysRoleChangeLogMapper;
import com.waternet.backend.entity.SysUser;
import com.waternet.backend.mapper.SysUserMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * 角色变更审计日志查询服务。
 */
@Service
@RequiredArgsConstructor
public class RoleChangeLogService {

    private final SysRoleChangeLogMapper roleChangeLogMapper;
    private final SysUserMapper sysUserMapper;

    /**
     * 查询最近的角色变更记录，供管理员审计。
     */
    public List<RoleChangeLogResponse> listRecent(int limit) {
        int size = Math.min(Math.max(limit, 1), 200);
        List<SysRoleChangeLog> logs = roleChangeLogMapper.selectList(
                new LambdaQueryWrapper<SysRoleChangeLog>()
                        .orderByDesc(SysRoleChangeLog::getChangeTime)
                        .last("LIMIT " + size));

        Map<Integer, String> usernameMap = loadUsernameMap(logs);
        return logs.stream()
                .map(log -> toResponse(log, usernameMap))
                .collect(Collectors.toList());
    }

    private Map<Integer, String> loadUsernameMap(List<SysRoleChangeLog> logs) {
        Set<Integer> userIds = logs.stream()
                .flatMap(log -> Stream.of(log.getUserId(), log.getOperatorId()))
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        if (userIds.isEmpty()) {
            return Map.of();
        }
        return sysUserMapper.selectByIds(userIds).stream()
                .collect(Collectors.toMap(SysUser::getUserId, SysUser::getUserName, (a, b) -> a));
    }

    private RoleChangeLogResponse toResponse(SysRoleChangeLog log, Map<Integer, String> usernameMap) {
        return RoleChangeLogResponse.builder()
                .logId(log.getLogId())
                .userId(log.getUserId())
                .username(usernameMap.get(log.getUserId()))
                .oldRole(log.getOldRole())
                .oldRoleName(resolveRoleName(log.getOldRole()))
                .newRole(log.getNewRole())
                .newRoleName(resolveRoleName(log.getNewRole()))
                .operatorId(log.getOperatorId())
                .operatorName(usernameMap.get(log.getOperatorId()))
                .effectMode(log.getEffectMode())
                .changeTime(log.getChangeTime())
                .build();
    }

    private String resolveRoleName(Short roleId) {
        try {
            return UserRole.fromId(roleId).getName();
        } catch (IllegalArgumentException ex) {
            return "未知角色";
        }
    }
}
