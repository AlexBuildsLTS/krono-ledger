package com.kronoledger.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.kronoledger.security.RateLimitFilter;
import com.kronoledger.security.RateLimitService;
import com.kronoledger.security.TenantPrincipal;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.ObjectMapper;

class RateLimitIT extends AbstractIntegrationTest {

    @Autowired
    private RateLimitService rateLimitService;

    @Autowired
    private StringRedisTemplate stringRedisTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void enforcesSlidingWindowQuotaAtomicallyInRedisLuaScript() {
        String subject = "it-subject-" + UUID.randomUUID();

        var first = rateLimitService.checkAllowed(subject, 3);
        var second = rateLimitService.checkAllowed(subject, 3);
        var third = rateLimitService.checkAllowed(subject, 3);
        var fourth = rateLimitService.checkAllowed(subject, 3);

        assertThat(first.allowed()).isTrue();
        assertThat(first.remaining()).isEqualTo(2L);
        assertThat(second.allowed()).isTrue();
        assertThat(second.remaining()).isEqualTo(1L);
        assertThat(third.allowed()).isTrue();
        assertThat(third.remaining()).isZero();

        assertThat(fourth.allowed()).isFalse();
        assertThat(fourth.remaining()).isZero();
        assertThat(fourth.retryAfterSeconds()).isEqualTo(60L);
    }

    @Test
    void emitsRfc9457ProblemDetailWith429WhenApiKeyQuotaExhausted() throws Exception {
        RateLimitService strictLimiter = new RateLimitService(
                stringRedisTemplate,
                new SimpleMeterRegistry(),
                true,
                1
        );
        RateLimitFilter filter = new RateLimitFilter(strictLimiter, objectMapper);
        TenantPrincipal principal = new TenantPrincipal(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "kl_test_rl",
                List.of("ledger:read")
        );

        try {
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(principal, null, List.of())
            );

            MockHttpServletResponse firstRes = new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/accounts"), firstRes, new MockFilterChain());
            assertThat(firstRes.getStatus()).isEqualTo(200);
            assertThat(firstRes.getHeader("X-RateLimit-Limit")).isEqualTo("1");
            assertThat(firstRes.getHeader("X-RateLimit-Remaining")).isEqualTo("0");

            MockHttpServletResponse secondRes = new MockHttpServletResponse();
            filter.doFilter(new MockHttpServletRequest("GET", "/api/v1/accounts"), secondRes, new MockFilterChain());
            assertThat(secondRes.getStatus()).isEqualTo(429);
            assertThat(secondRes.getHeader("Retry-After")).isEqualTo("60");
            assertThat(secondRes.getContentType()).startsWith("application/problem+json");
            assertThat(secondRes.getContentAsString()).contains("\"errorCode\":\"RATE_LIMIT_EXCEEDED\"");
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
