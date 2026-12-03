package com.neobank.common.security;

import com.neobank.auth.security.JwtProvider;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class SigningSecretValidationTest {

    @Test
    void webhookSecretMustBeAtLeast32Bytes() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new WebhookSignatureVerifier("too-short"));
    }

    @Test
    void jwtSecretMustBeAtLeast32Bytes() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new JwtProvider("too-short", 1800));
    }
}
