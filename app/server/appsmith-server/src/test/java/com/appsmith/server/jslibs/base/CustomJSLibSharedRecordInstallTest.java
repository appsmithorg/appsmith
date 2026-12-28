package com.appsmith.server.jslibs.base;

import com.appsmith.external.models.CreatorContextType;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.CustomJSLib;
import com.appsmith.server.domains.User;
import com.appsmith.server.domains.Workspace;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.MockPluginExecutor;
import com.appsmith.server.helpers.PluginExecutorHelper;
import com.appsmith.server.repositories.CustomJSLibRepository;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.ApplicationPageService;
import com.appsmith.server.services.WorkspaceService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.test.context.support.WithUserDetails;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Drives the library install entry point as a second user, against a library record that an application
 * in another workspace already uses.
 */
@SpringBootTest
class CustomJSLibSharedRecordInstallTest {

    private static final String STORED_DOCS_URL = "https://docs.example.com/shared-lib";
    private static final String STORED_DEFS = "{\"!name\":\"LIB/sharedLib\"}";

    @Autowired
    CustomJSLibService customJSLibService;

    @Autowired
    CustomJSLibRepository customJSLibRepository;

    @Autowired
    ApplicationPageService applicationPageService;

    @Autowired
    WorkspaceService workspaceService;

    @Autowired
    UserRepository userRepository;

    @MockitoBean
    PluginExecutorHelper pluginExecutorHelper;

    private String libraryUrl;
    private String ownerApplicationId;
    private User otherUser;
    private String otherApplicationId;

    @BeforeEach
    void setUp() {
        Mockito.when(pluginExecutorHelper.getPluginExecutor(Mockito.any()))
                .thenReturn(Mono.just(new MockPluginExecutor()));
        libraryUrl = "https://cdn.example.com/" + UUID.randomUUID() + "/shared-lib.js";
        otherUser = userRepository.findByEmail("usertest@usertest.com").block();
    }

    private <I> Mono<I> runAs(Mono<I> input, User user) {
        return input.contextWrite(ctx -> {
            SecurityContext securityContext = new SecurityContextImpl(
                    new UsernamePasswordAuthenticationToken(user, "password", user.getAuthorities()));
            return ctx.put(SecurityContext.class, Mono.just(securityContext));
        });
    }

    private Mono<Application> createApplication(String name) {
        Workspace workspace = new Workspace();
        workspace.setName(name + " workspace");
        Application application = new Application();
        application.setName(name + " app");
        return workspaceService
                .create(workspace)
                .flatMap(created -> applicationPageService.createApplication(application, created.getId()));
    }

    /** The current user (api_user) installs the library first, then the other user gets an application. */
    private void installStoredLibraryAndCreateOtherApplication() {
        ownerApplicationId = createApplication("Shared library owner").block().getId();
        CustomJSLib stored =
                new CustomJSLib("sharedLib", Set.of("sharedLib"), libraryUrl, STORED_DOCS_URL, "1.0.0", STORED_DEFS);
        customJSLibService
                .addJSLibsToContext(ownerApplicationId, CreatorContextType.APPLICATION, Set.of(stored), false)
                .block();

        otherApplicationId = runAs(createApplication("Shared library other"), otherUser)
                .block()
                .getId();
    }

    private CustomJSLib storedRecord() {
        CustomJSLib key = new CustomJSLib();
        key.setAccessor(Set.of("sharedLib"));
        key.setUrl(libraryUrl);
        return customJSLibRepository.findUniqueCustomJsLib(key).block();
    }

    @Test
    @DisplayName("install by another user keeps the stored record")
    @WithUserDetails(value = "api_user")
    void should_keepStoredRecord_when_otherUserInstallsSameLibraryWithDifferentMetadata() {
        // Given
        installStoredLibraryAndCreateOtherApplication();
        CustomJSLib incoming = new CustomJSLib(
                "renamedLib",
                Set.of("sharedLib"),
                libraryUrl,
                "https://other.example.com/docs",
                "9.9.9",
                STORED_DEFS + "{\"extra\":\"definitions\"}");

        // When
        Mono<Boolean> install = runAs(
                customJSLibService.addJSLibsToContext(
                        otherApplicationId, CreatorContextType.APPLICATION, Set.of(incoming), true),
                otherUser);

        // Then
        StepVerifier.create(install).expectNext(true).verifyComplete();
        CustomJSLib stored = storedRecord();
        assertThat(stored.getName()).isEqualTo("sharedLib");
        assertThat(stored.getVersion()).isEqualTo("1.0.0");
        assertThat(stored.getDocsUrl()).isEqualTo(STORED_DOCS_URL);
        assertThat(stored.getDefs()).isEqualTo(STORED_DEFS);
    }

    @Test
    @WithUserDetails(value = "api_user")
    void should_addLibraryToOwnApplication_when_otherUserInstallsLibraryThatAlreadyExists() {
        // Given
        installStoredLibraryAndCreateOtherApplication();
        CustomJSLib incoming =
                new CustomJSLib("sharedLib", Set.of("sharedLib"), libraryUrl, STORED_DOCS_URL, "1.0.0", STORED_DEFS);

        // When
        Mono<List<CustomJSLib>> librariesOfOtherApplication = runAs(
                customJSLibService
                        .addJSLibsToContext(otherApplicationId, CreatorContextType.APPLICATION, Set.of(incoming), false)
                        .then(customJSLibService.getAllJSLibsInContext(
                                otherApplicationId, CreatorContextType.APPLICATION, false)),
                otherUser);

        // Then
        StepVerifier.create(librariesOfOtherApplication)
                .assertNext(libraries -> assertThat(libraries)
                        .extracting(CustomJSLib::getUidString)
                        .contains("sharedLib_" + libraryUrl))
                .verifyComplete();
    }

    @Test
    @DisplayName("a different library with the same key is refused")
    @WithUserDetails(value = "api_user")
    void should_rejectInstall_when_otherLibraryHasSameKeyAsStoredRecord() {
        // Given
        installStoredLibraryAndCreateOtherApplication();
        // A library with different accessor and url values and the same uidString as the stored record.
        CustomJSLib incoming = new CustomJSLib(
                "collidingLib",
                Set.of(),
                "sharedLib_" + libraryUrl,
                "https://other.example.com/docs",
                "9.9.9",
                STORED_DEFS + "{\"extra\":\"definitions\"}");
        assertThat(incoming.getUidString()).isEqualTo(storedRecord().getUidString());

        // When
        Mono<Boolean> install = runAs(
                customJSLibService.addJSLibsToContext(
                        otherApplicationId, CreatorContextType.APPLICATION, Set.of(incoming), true),
                otherUser);

        // Then
        StepVerifier.create(install)
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(AppsmithException.class);
                    assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.INVALID_PARAMETER);
                    assertThat(error.getMessage()).isEqualTo(AppsmithError.INVALID_PARAMETER.getMessage("url"));
                })
                .verify();
        CustomJSLib stored = storedRecord();
        assertThat(stored.getUrl()).isEqualTo(libraryUrl);
        assertThat(stored.getAccessor()).containsExactly("sharedLib");
        assertThat(stored.getDocsUrl()).isEqualTo(STORED_DOCS_URL);
    }
}
