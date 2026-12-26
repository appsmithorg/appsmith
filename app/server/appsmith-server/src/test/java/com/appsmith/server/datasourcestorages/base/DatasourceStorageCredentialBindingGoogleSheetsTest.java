package com.appsmith.server.datasourcestorages.base;

import com.appsmith.external.models.AuthenticationDTO;
import com.appsmith.external.models.AuthenticationResponse;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.DatasourceStorage;
import com.appsmith.external.models.Endpoint;
import com.appsmith.external.models.OAuth2;
import com.appsmith.external.models.Property;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.helpers.PluginExecutorHelper;
import com.appsmith.server.plugins.base.PluginService;
import com.appsmith.server.repositories.DatasourceStorageRepository;
import com.appsmith.server.services.AnalyticsService;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.services.OrganizationService;
import com.appsmith.server.solutions.DatasourcePermission;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

@ExtendWith(MockitoExtension.class)
class DatasourceStorageCredentialBindingGoogleSheetsTest {

    @Mock
    private DatasourceStorageRepository repository;

    @Mock
    private DatasourcePermission datasourcePermission;

    @Mock
    private PluginService pluginService;

    @Mock
    private PluginExecutorHelper pluginExecutorHelper;

    @Mock
    private AnalyticsService analyticsService;

    @Mock
    private ConfigService configService;

    @Mock
    private OrganizationService organizationService;

    private DatasourceStorageServiceCEImpl datasourceStorageService;

    @BeforeEach
    void setUp() {
        datasourceStorageService = new DatasourceStorageServiceCEImpl(
                repository,
                datasourcePermission,
                pluginService,
                pluginExecutorHelper,
                analyticsService,
                configService,
                organizationService,
                new ObjectMapper());
    }

    @Test
    void should_reuseStoredOAuthTokens_when_onlyGoogleSheetsAuthorizedFileIdsChange() {
        // Given
        AuthenticationResponse authenticationResponse = managedOAuthTokens();
        DatasourceConfiguration storedConfiguration =
                configurationWithManagedOAuth("https://www.googleapis.com/auth/drive.file", authenticationResponse);
        storedConfiguration.setProperties(List.of(new Property(FieldName.EMAIL_ADDRESS, "sheets-user@example.com")));

        DatasourceConfiguration requestConfiguration =
                configurationWithManagedOAuthRequest("https://www.googleapis.com/auth/drive.file");
        requestConfiguration.setProperties(List.of(
                new Property(FieldName.EMAIL_ADDRESS, "sheets-user@example.com"),
                new Property(FieldName.USER_AUTHORIZED_SHEET_IDS, List.of("sheet-file-id-1"))));

        // When
        DatasourceCredentialBindingResult result = datasourceStorageService.bindStoredCredentials(
                storageWithConfiguration(requestConfiguration), storageWithConfiguration(storedConfiguration));
        DatasourceConfiguration boundConfiguration = result.datasourceStorage().getDatasourceConfiguration();
        OAuth2 boundOAuth = (OAuth2) boundConfiguration.getAuthentication();

        // Then
        assertThat(result.connectionConfigurationChanged()).isFalse();
        assertThat(result.changedConnectionSettingGroups()).isEmpty();
        assertThat(result.credentialSource()).isEqualTo(DatasourceCredentialBindingResult.CredentialSource.STORED);
        assertThat(boundOAuth.getAuthenticationResponse()).isSameAs(authenticationResponse);
        assertThat(boundOAuth.getAuthenticationStatus()).isEqualTo(AuthenticationDTO.AuthenticationStatus.SUCCESS);
        assertThat(boundOAuth.getIsAuthorized()).isTrue();
        assertThat(boundConfiguration.getProperties())
                .extracting(Property::getKey)
                .containsExactly(FieldName.EMAIL_ADDRESS, FieldName.USER_AUTHORIZED_SHEET_IDS);
        assertThat(boundConfiguration.getProperties().get(1).getValue()).isEqualTo(List.of("sheet-file-id-1"));
    }

    @Test
    void should_reuseStoredOAuthTokens_when_onlyGoogleSheetsEmailAddressIsAdded() {
        // Given
        AuthenticationResponse authenticationResponse = managedOAuthTokens();
        DatasourceConfiguration storedConfiguration =
                configurationWithManagedOAuth("https://www.googleapis.com/auth/drive.file", authenticationResponse);
        DatasourceConfiguration requestConfiguration =
                configurationWithManagedOAuthRequest("https://www.googleapis.com/auth/drive.file");
        requestConfiguration.setProperties(List.of(new Property(FieldName.EMAIL_ADDRESS, "sheets-user@example.com")));

        // When
        DatasourceCredentialBindingResult result = datasourceStorageService.bindStoredCredentials(
                storageWithConfiguration(requestConfiguration), storageWithConfiguration(storedConfiguration));
        OAuth2 boundOAuth =
                (OAuth2) result.datasourceStorage().getDatasourceConfiguration().getAuthentication();

        // Then
        assertThat(result.connectionConfigurationChanged()).isFalse();
        assertThat(result.credentialSource()).isEqualTo(DatasourceCredentialBindingResult.CredentialSource.STORED);
        assertThat(boundOAuth.getAuthenticationResponse()).isSameAs(authenticationResponse);
        assertThat(boundOAuth.getIsAuthorized()).isTrue();
        assertThat(result.datasourceStorage().getDatasourceConfiguration().getProperties())
                .extracting(Property::getKey, Property::getValue)
                .containsExactly(tuple(FieldName.EMAIL_ADDRESS, "sheets-user@example.com"));
    }

    @Test
    void should_clearStoredOAuthTokens_when_googleSheetsFileIdsChangeWithScope() {
        // Given
        AuthenticationResponse authenticationResponse = managedOAuthTokens();
        DatasourceConfiguration storedConfiguration =
                configurationWithManagedOAuth("https://www.googleapis.com/auth/drive.file", authenticationResponse);
        storedConfiguration.setProperties(List.of(new Property(FieldName.EMAIL_ADDRESS, "sheets-user@example.com")));

        DatasourceConfiguration requestConfiguration =
                configurationWithManagedOAuthRequest("https://www.googleapis.com/auth/spreadsheets.readonly");
        requestConfiguration.setProperties(List.of(
                new Property(FieldName.EMAIL_ADDRESS, "sheets-user@example.com"),
                new Property(FieldName.USER_AUTHORIZED_SHEET_IDS, List.of("sheet-file-id-1"))));

        // When
        DatasourceCredentialBindingResult result = datasourceStorageService.bindStoredCredentials(
                storageWithConfiguration(requestConfiguration), storageWithConfiguration(storedConfiguration));
        OAuth2 boundOAuth =
                (OAuth2) result.datasourceStorage().getDatasourceConfiguration().getAuthentication();

        // Then
        assertThat(result.connectionConfigurationChanged()).isTrue();
        assertThat(result.credentialSource()).isEqualTo(DatasourceCredentialBindingResult.CredentialSource.CLEARED);
        assertThat(boundOAuth.getAuthenticationResponse()).isNull();
        assertThat(boundOAuth.getAuthenticationStatus()).isEqualTo(AuthenticationDTO.AuthenticationStatus.NONE);
        assertThat(boundOAuth.getIsAuthorized()).isFalse();
    }

    @Test
    void should_clearStoredOAuthTokens_when_headersChangeAlongsideGoogleSheetsFileIds() {
        // Given
        AuthenticationResponse authenticationResponse = managedOAuthTokens();
        DatasourceConfiguration storedConfiguration =
                configurationWithManagedOAuth("https://www.googleapis.com/auth/drive.file", authenticationResponse);
        storedConfiguration.setHeaders(List.of(new Property("X-Tenant", "trusted")));
        storedConfiguration.setProperties(List.of(new Property(FieldName.EMAIL_ADDRESS, "sheets-user@example.com")));

        DatasourceConfiguration requestConfiguration =
                configurationWithManagedOAuthRequest("https://www.googleapis.com/auth/drive.file");
        requestConfiguration.setHeaders(List.of(new Property("X-Tenant", "changed")));
        requestConfiguration.setProperties(List.of(
                new Property(FieldName.EMAIL_ADDRESS, "sheets-user@example.com"),
                new Property(FieldName.USER_AUTHORIZED_SHEET_IDS, List.of("sheet-file-id-1"))));

        // When
        DatasourceCredentialBindingResult result = datasourceStorageService.bindStoredCredentials(
                storageWithConfiguration(requestConfiguration), storageWithConfiguration(storedConfiguration));
        OAuth2 boundOAuth =
                (OAuth2) result.datasourceStorage().getDatasourceConfiguration().getAuthentication();

        // Then
        assertThat(result.connectionConfigurationChanged()).isTrue();
        assertThat(result.changedConnectionSettingGroups()).contains("properties");
        assertThat(result.credentialSource()).isEqualTo(DatasourceCredentialBindingResult.CredentialSource.CLEARED);
        assertThat(boundOAuth.getAuthenticationResponse()).isNull();
        assertThat(boundOAuth.getAuthenticationStatus()).isEqualTo(AuthenticationDTO.AuthenticationStatus.NONE);
        assertThat(boundOAuth.getIsAuthorized()).isFalse();
    }

    @Test
    void should_clearStoredOAuthTokens_when_nonAllowlistedPropertyKeyChanges() {
        // Given
        AuthenticationResponse authenticationResponse = managedOAuthTokens();
        DatasourceConfiguration storedConfiguration =
                configurationWithManagedOAuth("https://www.googleapis.com/auth/drive.file", authenticationResponse);
        storedConfiguration.setProperties(List.of(
                new Property(FieldName.EMAIL_ADDRESS, "sheets-user@example.com"), new Property("account", "trusted")));

        DatasourceConfiguration requestConfiguration =
                configurationWithManagedOAuthRequest("https://www.googleapis.com/auth/drive.file");
        requestConfiguration.setProperties(List.of(
                new Property(FieldName.EMAIL_ADDRESS, "sheets-user@example.com"), new Property("account", "changed")));

        // When
        DatasourceCredentialBindingResult result = datasourceStorageService.bindStoredCredentials(
                storageWithConfiguration(requestConfiguration), storageWithConfiguration(storedConfiguration));
        OAuth2 boundOAuth =
                (OAuth2) result.datasourceStorage().getDatasourceConfiguration().getAuthentication();

        // Then
        assertThat(result.connectionConfigurationChanged()).isTrue();
        assertThat(result.changedConnectionSettingGroups()).contains("properties");
        assertThat(result.credentialSource()).isEqualTo(DatasourceCredentialBindingResult.CredentialSource.CLEARED);
        assertThat(boundOAuth.getAuthenticationResponse()).isNull();
        assertThat(boundOAuth.getAuthenticationStatus()).isEqualTo(AuthenticationDTO.AuthenticationStatus.NONE);
        assertThat(boundOAuth.getIsAuthorized()).isFalse();
    }

    private static AuthenticationResponse managedOAuthTokens() {
        AuthenticationResponse authenticationResponse = new AuthenticationResponse();
        authenticationResponse.setToken("access-token");
        authenticationResponse.setRefreshToken("refresh-token");
        return authenticationResponse;
    }

    private static DatasourceConfiguration configurationWithManagedOAuth(
            String scopeString, AuthenticationResponse authenticationResponse) {
        OAuth2 storedOAuth = new OAuth2();
        storedOAuth.setClientId("managed-client-id");
        storedOAuth.setScopeString(scopeString);
        storedOAuth.setAuthenticationStatus(AuthenticationDTO.AuthenticationStatus.SUCCESS);
        storedOAuth.setIsAuthorized(true);
        storedOAuth.setAuthenticationResponse(authenticationResponse);

        DatasourceConfiguration configuration = new DatasourceConfiguration();
        configuration.setEndpoints(List.of(new Endpoint("sheets.googleapis.com", 5432L)));
        configuration.setAuthentication(storedOAuth);
        return configuration;
    }

    private static DatasourceConfiguration configurationWithManagedOAuthRequest(String scopeString) {
        OAuth2 requestOAuth = new OAuth2();
        requestOAuth.setClientId("managed-client-id");
        requestOAuth.setScopeString(scopeString);
        requestOAuth.setAuthenticationStatus(AuthenticationDTO.AuthenticationStatus.SUCCESS);

        DatasourceConfiguration configuration = new DatasourceConfiguration();
        configuration.setEndpoints(List.of(new Endpoint("sheets.googleapis.com", 5432L)));
        configuration.setAuthentication(requestOAuth);
        return configuration;
    }

    private static DatasourceStorage storageWithConfiguration(DatasourceConfiguration configuration) {
        DatasourceStorage storage =
                new DatasourceStorage("datasource-id", "environment-id", configuration, null, null, null);
        storage.setId("storage-id");
        return storage;
    }
}
