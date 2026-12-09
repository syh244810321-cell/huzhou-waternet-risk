package com.waternet.backend.auth.interceptor;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.auth.security.SecurityUtils;
import com.waternet.backend.auth.security.UserPrincipal;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 接口权限拦截器，校验 @RequirePermission 声明的权限编码。
 */
@Component
public class PermissionInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(@NonNull HttpServletRequest request,
                             @NonNull HttpServletResponse response,
                             @NonNull Object handler) {
        if (!(handler instanceof HandlerMethod handlerMethod)) {
            return true;
        }

        RequirePermission methodPerm = handlerMethod.getMethodAnnotation(RequirePermission.class);
        RequirePermission classPerm = handlerMethod.getBeanType().getAnnotation(RequirePermission.class);
        RequirePermission required = methodPerm != null ? methodPerm : classPerm;
        if (required == null) {
            return true;
        }

        UserPrincipal principal = SecurityUtils.currentUser();
        if (!principal.hasPermission(required.value())) {
            throw new BusinessException(ErrorCode.FORBIDDEN);
        }
        return true;
    }
}
