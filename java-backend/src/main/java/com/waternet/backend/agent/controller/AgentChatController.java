package com.waternet.backend.agent.controller;

import com.waternet.backend.agent.dto.AgentChatRequest;
import com.waternet.backend.agent.service.AgentChatService;
import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 智能问答统一入口（管网哨兵）。
 *
 * <p>前端只认这一个接口；Python 服务负责意图路由、选工具、检索与生成，
 * 本接口负责登录鉴权、上下文透传与审计。</p>
 */
@RestController
@RequestMapping("/api/agent")
@RequiredArgsConstructor
public class AgentChatController {

    private final AgentChatService agentChatService;

    @PostMapping("/chat")
    @RequirePermission("api:agent:chat")
    public ApiResponse<Map<String, Object>> chat(
            @RequestBody AgentChatRequest request,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        return ApiResponse.ok(agentChatService.chat(request, authorization));
    }
}