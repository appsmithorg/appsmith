package com.appsmith.server.domains;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PasswordResetTokenTest {

    @Test
    void should_leaveOutTokenHash_when_tokenIsPrinted() {
        // Given
        PasswordResetToken token = new PasswordResetToken();
        token.setEmail("jane@example.com");
        token.setTokenHash("$2a$10$token-hash-text");

        // When
        String printed = token.toString();

        // Then
        assertThat(printed).doesNotContain("token-hash-text");
    }
}
