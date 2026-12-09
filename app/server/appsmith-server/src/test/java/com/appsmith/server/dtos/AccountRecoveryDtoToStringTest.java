package com.appsmith.server.dtos;

import com.appsmith.server.domains.AccountRecoveryLinkType;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

/** Printing a recovery object must not print the credential it holds, so that a log line cannot leak it. */
class AccountRecoveryDtoToStringTest {

    private static final String LINK = "https://my-instance.example.com/user/resetPassword?token=secret-token-text";

    @Test
    void should_leaveOutPassword_when_requestIsPrinted() {
        // Given
        AccountRecoveryLinkRequest request = new AccountRecoveryLinkRequest("jane@example.com", "Secret-Password-1");

        // When
        String printed = request.toString();

        // Then
        assertThat(printed).doesNotContain("Secret-Password-1");
    }

    @Test
    void should_leaveOutProofAndEmail_when_emergencyRequestIsPrinted() {
        // Given
        String proof = "0123456789abcdef".repeat(4);
        EmergencyAccountRecoveryRequest request =
                new EmergencyAccountRecoveryRequest("jane@example.com", proof, true, null);

        // When
        String printed = request.toString();

        // Then
        assertThat(printed).doesNotContain(proof).doesNotContain("jane@example.com");
    }

    @Test
    void should_leaveOutLink_when_responseIsPrinted() {
        // Given
        AccountRecoveryLinkResponse response =
                new AccountRecoveryLinkResponse(LINK, Instant.now(), AccountRecoveryLinkType.RECOVERY);

        // When
        String printed = response.toString();

        // Then
        assertThat(printed).doesNotContain("secret-token-text").doesNotContain("resetPassword");
    }

    @Test
    void should_leaveOutLink_when_passwordResetLinkIsPrinted() {
        // Given
        PasswordResetLink link = new PasswordResetLink(LINK, Instant.now(), AccountRecoveryLinkType.RECOVERY);

        // When
        String printed = link.toString();

        // Then
        assertThat(printed).doesNotContain("secret-token-text").doesNotContain("resetPassword");
    }
}
