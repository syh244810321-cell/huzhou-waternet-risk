/**
 * 用户权限与登录鉴权模块（第一阶段）。
 * <p>
 * 包结构说明：
 * <ul>
 *   <li>{@code controller} — REST 接口层，使用 {@link com.waternet.backend.auth.annotation.RequirePermission} 声明接口权限</li>
 *   <li>{@code service} — 业务逻辑：登录鉴权、RBAC、用户/角色/权限管理</li>
 *   <li>{@code security} — Spring Security 过滤器、JWT 工具、用户主体</li>
 *   <li>{@code interceptor} — MVC 拦截器，兜底校验接口权限</li>
 *   <li>{@code config} — 数据初始化（角色、权限、默认管理员）</li>
 *   <li>{@code task} — 定时任务（Token 黑名单清理等）</li>
 * </ul>
 */
package com.waternet.backend.auth;
