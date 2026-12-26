package com.tomato.dispatch;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;

@Component
@Order(1)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Duration WINDOW = Duration.ofMinutes(1);
    private static final long LIMIT_AUTH = 10;
    private static final long LIMIT_WRITE = 30;
    private static final long LIMIT_DEFAULT = 60;

    private final StringRedisTemplate redis;

    public RateLimitFilter(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI();
        return path.startsWith("/api/eval/")
                || path.equals("/api/payments/webhook")
                || path.startsWith("/docs")
                || path.startsWith("/swagger-ui")
                || path.startsWith("/v3/api-docs")
                || path.startsWith("/actuator");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        String method = request.getMethod();
        String clientKey = resolveClientKey(request);
        long limit = resolveLimit(path, method);
        String bucket = resolveBucket(path, method);

        String redisKey = "rl:" + bucket + ":" + clientKey;

        try {
            Long count = redis.opsForValue().increment(redisKey);
            if (count != null && count == 1L) {
                redis.expire(redisKey, WINDOW);
            }

            long remaining = Math.max(0L, limit - (count == null ? 0L : count));
            response.setHeader("X-RateLimit-Limit", String.valueOf(limit));
            response.setHeader("X-RateLimit-Remaining", String.valueOf(remaining));

            if (count != null && count > limit) {
                Long ttl = redis.getExpire(redisKey);
                long retryAfter = (ttl != null && ttl > 0) ? ttl : WINDOW.toSeconds();
                response.setHeader("Retry-After", String.valueOf(retryAfter));
                response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                response.getWriter().write("{\"error\":\"rate_limit_exceeded\",\"retry_after\":" + retryAfter + "}");
                return;
            }
        } catch (Exception ignored) {
        }

        filterChain.doFilter(request, response);
    }

    private String resolveClientKey(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    private String resolveBucket(String path, String method) {
        if (path.startsWith("/api/auth/")) {
            return "auth";
        }
        if ("POST".equalsIgnoreCase(method) && (path.equals("/api/orders") || path.endsWith("/location"))) {
            return "write";
        }
        return "default";
    }

    private long resolveLimit(String path, String method) {
        String bucket = resolveBucket(path, method);
        return switch (bucket) {
            case "auth" -> LIMIT_AUTH;
            case "write" -> LIMIT_WRITE;
            default -> LIMIT_DEFAULT;
        };
    }
}