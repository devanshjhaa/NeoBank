package com.neobank.common.ratelimit;

import com.neobank.auth.security.AuthPrincipal;
import com.neobank.common.exception.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

@Component
public class RateLimitInterceptor implements HandlerInterceptor {

    private final RateLimitService rateLimitService;
    private final RateLimitProperties properties;

    public RateLimitInterceptor(RateLimitService rateLimitService, RateLimitProperties properties) {
        this.rateLimitService = rateLimitService;
        this.properties = properties;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String path = request.getServletPath();
        if (isExempt(request, path)) {
            return true;
        }

        Actor actor = actorFor(request);
        if (!check(response, "general", actor.key(), properties.general(), actor.premium())) {
            return false;
        }

        if (isChat(path)) {
            return check(response, "chat", actor.key(), properties.chat(), actor.premium());
        }
        if (isFinancialWrite(request.getMethod(), path)) {
            return check(response, "financial-write", actor.key(), properties.financialWrite(), actor.premium());
        }
        return true;
    }

    private boolean check(HttpServletResponse response, String bucket, String subject,
                          RateLimitProperties.Limit limit, boolean premium) {
        if (rateLimitService.allow(bucket, subject, limit, premium)) {
            return true;
        }

        response.setHeader("Retry-After", Long.toString(Math.max(1, limit.window().toSeconds())));
        throw ApiException.tooManyRequests("RATE_LIMIT_EXCEEDED", "Too many requests. Please try again later.");
    }

    private Actor actorFor(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof AuthPrincipal principal) {
            return new Actor("user:" + principal.getUserId(),
                    "PREMIUM".equals(principal.getTier()) || "ADMIN".equals(principal.getTier()));
        }

        String remoteAddress = request.getRemoteAddr();
        return new Actor("ip:" + (remoteAddress == null || remoteAddress.isBlank() ? "unknown" : remoteAddress),
                false);
    }

    private boolean isExempt(HttpServletRequest request, String path) {
        return "OPTIONS".equalsIgnoreCase(request.getMethod())
                || path.equals("/livez")
                || path.equals("/readyz")
                || path.startsWith("/actuator/");
    }

    private boolean isChat(String path) {
        return path.equals("/chat") || path.startsWith("/chat/");
    }

    private boolean isFinancialWrite(String method, String path) {
        boolean write = "POST".equalsIgnoreCase(method)
                || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method)
                || "DELETE".equalsIgnoreCase(method);
        return write && (path.equals("/transfer")
                || path.startsWith("/topup/")
                || path.equals("/topups")
                || path.startsWith("/topups/")
                || path.equals("/payout")
                || path.startsWith("/payout/")
                || path.startsWith("/premium/"));
    }

    private record Actor(String key, boolean premium) {}
}
