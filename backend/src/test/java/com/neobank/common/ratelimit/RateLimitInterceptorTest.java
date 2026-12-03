package com.neobank.common.ratelimit;

import com.neobank.common.exception.ApiException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;

import org.springframework.security.core.context.SecurityContextHolder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RateLimitInterceptorTest {

    private final RateLimitProperties properties = new RateLimitProperties(
            new RateLimitProperties.Limit(60, Duration.ofMinutes(1)),
            new RateLimitProperties.Limit(5, Duration.ofMinutes(15)),
            new RateLimitProperties.Limit(10, Duration.ofMinutes(1)),
            new RateLimitProperties.Limit(20, Duration.ofMinutes(1)),
            2);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void returns429WhenChatSpecificLimitIsExceeded() throws Exception {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        RateLimitInterceptor interceptor = new RateLimitInterceptor(rateLimitService, properties);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/chat");
        request.setServletPath("/chat");
        request.setRemoteAddr("203.0.113.8");
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(rateLimitService.allow("general", "ip:203.0.113.8", properties.general(), false))
                .thenReturn(true);
        when(rateLimitService.allow("chat", "ip:203.0.113.8", properties.chat(), false))
                .thenReturn(false);

        assertThatThrownBy(() -> interceptor.preHandle(request, response, new Object()))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.getStatus().value()).isEqualTo(429));

        assertThat(response.getHeader("Retry-After")).isEqualTo("60");
        verify(rateLimitService).allow("general", "ip:203.0.113.8", properties.general(), false);
        verify(rateLimitService).allow("chat", "ip:203.0.113.8", properties.chat(), false);
    }

    @Test
    void appliesGeneralLimitToWebhookRequests() {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        RateLimitInterceptor interceptor = new RateLimitInterceptor(rateLimitService, properties);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/webhooks/topup/confirm");
        request.setServletPath("/webhooks/topup/confirm");
        request.setRemoteAddr("203.0.113.8");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(rateLimitService.allow("general", "ip:203.0.113.8", properties.general(), false))
                .thenReturn(false);

        assertThatThrownBy(() -> interceptor.preHandle(request, response, new Object()))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.getStatus().value()).isEqualTo(429));
    }

    @Test
    void appliesFinancialWriteLimitToTopupOrderCreation() throws Exception {
        RateLimitService rateLimitService = mock(RateLimitService.class);
        RateLimitInterceptor interceptor = new RateLimitInterceptor(rateLimitService, properties);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/v1/topups");
        request.setServletPath("/topups");
        request.setRemoteAddr("203.0.113.8");
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(rateLimitService.allow("general", "ip:203.0.113.8", properties.general(), false))
                .thenReturn(true);
        when(rateLimitService.allow("financial-write", "ip:203.0.113.8", properties.financialWrite(), false))
                .thenReturn(false);

        assertThatThrownBy(() -> interceptor.preHandle(request, response, new Object()))
                .isInstanceOfSatisfying(ApiException.class,
                        ex -> assertThat(ex.getStatus().value()).isEqualTo(429));

        verify(rateLimitService).allow(
                "financial-write", "ip:203.0.113.8", properties.financialWrite(), false);
    }
}
