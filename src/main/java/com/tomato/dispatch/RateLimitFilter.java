package com.tomato.dispatch;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import org.springframework.core.annotation.Order;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

@Component
@Order(1)
public class RateLimitFilter extends OncePerRequestFilter {

    private static final Duration WINDOW = Duration.ofMinutes(1);
    private static final long LIMIT_AUTH = 10;
    private static final long LIMIT_WRITE = 60;
    private static final long LIMIT_DEFAULT = 180;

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
                || path.startsWith("/actuator")
                || path.startsWith("/health");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String path = request.getRequestURI();
        String method = request.getMethod();
        String bucket = resolveBucket(path, method);
        long limit = resolveLimit(bucket);
        String clientKey = resolveClientKey(request, bucket);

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
            // Fail open if Redis is temporarily unavailable so API availability isn't impacted
        }

        filterChain.doFilter(request, response);
    }

    private String resolveClientKey(HttpServletRequest request, String bucket) {
        // Always rate-limit auth endpoints by client IP to stop credential brute-forcing
        if (!"auth".equals(bucket)) {
            String authHeader = request.getHeader("Authorization");
            if (authHeader != null && authHeader.startsWith("Bearer ") && authHeader.length() > 7) {
                String token = authHeader.substring(7).trim();
                if (!token.isEmpty()) {
                    // Key authenticated traffic per token hash so 100+ simulated riders behind one IP
                    // each receive their own fair rate-limit bucket without false 429s
                    return "tok:" + shortSha256(token);
                }
            }
        }
        return "ip:" + resolveClientIp(request);
    }

    private String resolveClientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr() != null ? request.getRemoteAddr() : "unknown";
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

    private long resolveLimit(String bucket) {
        return switch (bucket) {
            case "auth" -> LIMIT_AUTH;
            case "write" -> LIMIT_WRITE;
            default -> LIMIT_DEFAULT;
        };
    }

    private String shortSha256(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(input.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            return Integer.toHexString(input.hashCode());
        }
    }
}
