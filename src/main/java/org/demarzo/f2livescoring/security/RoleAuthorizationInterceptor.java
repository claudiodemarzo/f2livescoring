package org.demarzo.f2livescoring.security;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.demarzo.f2livescoring.exception.ForbiddenException;
import org.demarzo.f2livescoring.exception.UnauthorizedException;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class RoleAuthorizationInterceptor implements HandlerInterceptor {

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod handlerMethod)) {
            return true;
        }

        RequireRole requireRole = handlerMethod.getMethodAnnotation(RequireRole.class);
        if (requireRole == null) {
            requireRole = handlerMethod.getBeanType().getAnnotation(RequireRole.class);
        }
        if (requireRole == null || requireRole.value() == Role.PUBLIC) {
            return true;
        }

        AuthPrincipal principal = AuthContext.current();
        if (!principal.atLeast(requireRole.value())) {
            if (principal.role() == Role.PUBLIC) {
                throw new UnauthorizedException("API key required for role " + requireRole.value());
            }
            throw new ForbiddenException("Insufficient permissions. Required role: " + requireRole.value());
        }
        return true;
    }
}
