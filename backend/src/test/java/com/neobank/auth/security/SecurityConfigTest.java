package com.neobank.auth.security;

import com.neobank.user.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class SecurityConfigTest {

    @Test
    void corsUsesConfiguredOriginsAndTrimsWhitespace() {
        SecurityConfig securityConfig = new SecurityConfig(
                mock(JwtProvider.class),
                mock(RefreshTokenService.class),
                mock(UserRepository.class),
                mock(UserRoleRepository.class),
                "https://wallet.example.com, https://admin.example.com");

        var cors = securityConfig.corsConfigurationSource()
                .getCorsConfiguration(new MockHttpServletRequest("GET", "/api/v1/auth/login"));

        assertThat(cors).isNotNull();
        assertThat(cors.getAllowedOrigins())
                .containsExactly("https://wallet.example.com", "https://admin.example.com");
    }
}
