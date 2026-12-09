package com.waternet.backend.auth.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.waternet.backend.auth.dto.response.LoginLogResponse;
import com.waternet.backend.auth.entity.SysLoginLog;
import com.waternet.backend.auth.mapper.SysLoginLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.stream.Collectors;

/**
 * 登录日志记录与查询服务。
 */
@Service
@RequiredArgsConstructor
public class LoginLogService {

    private final SysLoginLogMapper loginLogMapper;

    public void record(String username, Integer userId, String ip, boolean success, String failReason) {
        SysLoginLog log = new SysLoginLog();
        log.setUserName(username);
        log.setUserId(userId);
        log.setLoginIp(ip);
        log.setLoginTime(LocalDateTime.now());
        log.setSuccess(success);
        log.setFailReason(failReason);
        loginLogMapper.insert(log);
    }

    public List<LoginLogResponse> listRecent(int limit) {
        int size = Math.min(Math.max(limit, 1), 200);
        return loginLogMapper.selectList(new LambdaQueryWrapper<SysLoginLog>()
                        .orderByDesc(SysLoginLog::getLoginTime)
                        .last("LIMIT " + size))
                .stream()
                .map(log -> LoginLogResponse.builder()
                        .logId(log.getLogId())
                        .userId(log.getUserId())
                        .userName(log.getUserName())
                        .loginIp(log.getLoginIp())
                        .loginTime(log.getLoginTime())
                        .success(log.getSuccess())
                        .failReason(log.getFailReason())
                        .build())
                .collect(Collectors.toList());
    }
}
