package com.tomato.dispatch.test;

import com.tomato.dispatch.RateLimitFilter;
import jakarta.servlet.FilterChain;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RateLimitFilterTest {

    @Test
    @SuppressWarnings("unchecked")
    void authenticatedActorsBehindSameIpGetSeparateRateLimitBuckets() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(redis.expire(anyString(), any(Duration.class))).thenReturn(true);

        Map<String, Long> counters = new HashMap<>();
        when(valueOps.increment(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return counters.merge(key, 1L, Long::sum);
        });

        RateLimitFilter filter = new RateLimitFilter(redis);
        FilterChain chain = mock(FilterChain.class);

        MockHttpServletRequest rider1 = new MockHttpServletRequest("POST", "/api/riders/1/location");
        rider1.setRemoteAddr("10.0.0.1");
        rider1.addHeader("Authorization", "Bearer token-rider-one");

        MockHttpServletRequest rider2 = new MockHttpServletRequest("POST", "/api/riders/2/location");
        rider2.setRemoteAddr("10.0.0.1");
        rider2.addHeader("Authorization", "Bearer token-rider-two");

        // Rider 1 fills its 60/min bucket + 1 extra -> 429
        for (int i = 0; i < 60; i++) {
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(rider1, res, chain);
            assertEquals(200, res.getStatus());
        }
        MockHttpServletResponse rider1Blocked = new MockHttpServletResponse();
        filter.doFilter(rider1, rider1Blocked, chain);
        assertEquals(429, rider1Blocked.getStatus());

        // Rider 2 on the exact same IP still gets 200 OK
        MockHttpServletResponse rider2Res = new MockHttpServletResponse();
        filter.doFilter(rider2, rider2Res, chain);
        assertEquals(200, rider2Res.getStatus());
        verify(chain, times(61)).doFilter(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void authEndpointsRemainStrictlyIpLimitedAt10PerMinute() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(valueOps);
        when(redis.expire(anyString(), any(Duration.class))).thenReturn(true);

        Map<String, Long> counters = new HashMap<>();
        when(valueOps.increment(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return counters.merge(key, 1L, Long::sum);
        });

        RateLimitFilter filter = new RateLimitFilter(redis);
        FilterChain chain = mock(FilterChain.class);

        for (int i = 0; i < 10; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
            req.setRemoteAddr("203.0.113.5");
            req.addHeader("Authorization", "Bearer spoofed-" + i);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, chain);
            assertEquals(200, res.getStatus());
        }

        MockHttpServletRequest req11 = new MockHttpServletRequest("POST", "/api/auth/login");
        req11.setRemoteAddr("203.0.113.5");
        req11.addHeader("Authorization", "Bearer spoofed-11");
        MockHttpServletResponse res11 = new MockHttpServletResponse();
        filter.doFilter(req11, res11, chain);
        assertEquals(429, res11.getStatus());
    }

    @Test
    void evalWebhookDocsAndHealthBypassRateLimiting() throws Exception {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        RateLimitFilter filter = new RateLimitFilter(redis);
        FilterChain chain = mock(FilterChain.class);

        for (String path : new String[]{"/api/eval/actors", "/api/payments/webhook", "/docs", "/health", "/health/db"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", path);
            MockHttpServletResponse res = new MockHttpServletResponse();
            filter.doFilter(req, res, chain);
            assertEquals(200, res.getStatus());
        }
        verify(redis, times(0)).opsForValue();
    }
}
