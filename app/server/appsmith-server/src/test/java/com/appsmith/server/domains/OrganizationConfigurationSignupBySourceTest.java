package com.appsmith.server.domains;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

/** Which sign-in sources may create a new account, by the form signup and single sign-on signup settings. */
class OrganizationConfigurationSignupBySourceTest {

    private static Boolean parse(String value) {
        return "unset".equals(value) ? null : Boolean.valueOf(value);
    }

    @ParameterizedTest(name = "form disabled {0}, SSO disabled {1}, source {2} -> refused {3}")
    @CsvSource({
        // An unset single sign-on setting follows form signup, as before the two were split.
        "unset, unset, FORM,     false",
        "unset, unset, GOOGLE,   false",
        "true,  unset, FORM,     true",
        "true,  unset, GOOGLE,   true",
        "true,  unset, KEYCLOAK, true",
        "false, unset, OIDC,     false",
        // Once set, each setting covers only its own sources.
        "true,  false, FORM,     true",
        "true,  false, GOOGLE,   false",
        "true,  false, GITHUB,   false",
        "true,  false, OIDC,     false",
        "true,  false, KEYCLOAK, false",
        "false, true,  FORM,     false",
        "false, true,  GOOGLE,   true",
        "false, true,  GITHUB,   true",
        "false, true,  OIDC,     true",
        "false, true,  KEYCLOAK, true",
        "true,  true,  FORM,     true",
        "true,  true,  OIDC,     true",
        "false, false, FORM,     false",
        "false, false, KEYCLOAK, false",
    })
    void should_refuseSignupOnlyForCoveredSources_when_signupSettingsAreSet(
            String formSignupDisabled, String ssoSignupDisabled, LoginSource source, boolean refused) {
        // Given
        OrganizationConfiguration configuration = new OrganizationConfiguration();
        configuration.setIsSignupDisabled(parse(formSignupDisabled));
        configuration.setIsSsoSignupDisabled(parse(ssoSignupDisabled));

        // When
        boolean result = configuration.refusesSignupFrom(source);

        // Then
        assertThat(result).isEqualTo(refused);
    }

    @Test
    void should_applyFormSignupSetting_when_sourceIsMissing() {
        // Given
        OrganizationConfiguration configuration = new OrganizationConfiguration();
        configuration.setIsSignupDisabled(true);
        configuration.setIsSsoSignupDisabled(false);

        // When
        boolean result = configuration.refusesSignupFrom(null);

        // Then
        assertThat(result).isTrue();
    }

    @ParameterizedTest(name = "stored form {0}, stored SSO {1} -> client SSO {2}")
    @CsvSource({
        "unset, unset, false",
        "true, unset, true",
        "false, unset, false",
        "true, false, false",
        "false, true, true"
    })
    void should_sendTheSsoSignupValueInEffect_when_configurationIsCopiedForTheClient(
            String formSignupDisabled, String ssoSignupDisabled, boolean expected) {
        // Given
        OrganizationConfiguration stored = new OrganizationConfiguration();
        stored.setIsSignupDisabled(parse(formSignupDisabled));
        stored.setIsSsoSignupDisabled(parse(ssoSignupDisabled));
        OrganizationConfiguration forClient = new OrganizationConfiguration();

        // When
        forClient.copyNonSensitiveValues(stored);

        // Then
        assertThat(forClient.getIsSsoSignupDisabled()).isEqualTo(expected);
    }

    @Test
    void should_hideTheSsoSignupSetting_when_configurationIsStrippedForAnonymousUsers() {
        // Given
        OrganizationConfiguration configuration = new OrganizationConfiguration();
        configuration.setIsSsoSignupDisabled(true);

        // When
        configuration.stripFieldsForAnonymousUser();

        // Then
        assertThat(configuration.getIsSsoSignupDisabled()).isNull();
    }
}
