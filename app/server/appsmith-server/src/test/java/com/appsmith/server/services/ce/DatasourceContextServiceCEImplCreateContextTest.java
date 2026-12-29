package com.appsmith.server.services.ce;

import com.appsmith.external.constants.PluginConstants;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.DatasourceStorage;
import com.appsmith.external.plugins.PluginExecutor;
import com.appsmith.server.datasources.base.DatasourceService;
import com.appsmith.server.datasourcestorages.base.DatasourceStorageService;
import com.appsmith.server.domains.DatasourceContext;
import com.appsmith.server.domains.DatasourceContextIdentifier;
import com.appsmith.server.domains.Plugin;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.PluginExecutorHelper;
import com.appsmith.server.plugins.base.PluginService;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.services.FeatureFlagService;
import com.appsmith.server.solutions.DatasourcePermission;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.Disposable;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.test.StepVerifier;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A connection that is created but not kept in {@code datasourceContextMap} can never be closed: a pooled plugin keeps
 * retrying logins on it until the server restarts. Each connection these tests create stays pending until the test
 * completes it. The virtual scheduler runs all work on the test thread, so the order of the callers is fixed.
 */
@ExtendWith(MockitoExtension.class)
class DatasourceContextServiceCEImplCreateContextTest {

    @Mock
    private DatasourceService datasourceService;

    @Mock
    private DatasourceStorageService datasourceStorageService;

    @Mock
    private PluginService pluginService;

    @Mock
    private PluginExecutorHelper pluginExecutorHelper;

    @Mock
    private ConfigService configService;

    @Mock
    private DatasourcePermission datasourcePermission;

    @Mock
    private FeatureFlagService featureFlagService;

    @Mock
    private PluginExecutor<Object> pluginExecutor;

    private final List<Sinks.One<Object>> pendingConnections = new ArrayList<>();
    private final List<Throwable> unexpectedErrors = new ArrayList<>();
    private final Plugin plugin = new Plugin();

    private VirtualTimeScheduler scheduler;
    private DatasourceContextServiceCEImpl service;
    private DatasourceContextIdentifier key;

    @BeforeEach
    void setup() {
        scheduler = VirtualTimeScheduler.getOrSet();
        service = new DatasourceContextServiceCEImpl(
                datasourceService,
                datasourceStorageService,
                pluginService,
                pluginExecutorHelper,
                configService,
                datasourcePermission,
                featureFlagService);
        plugin.setId("plugin-1");
        plugin.setPackageName("postgres-plugin");
        key = service.initializeDatasourceContextIdentifier(storageUpdatedAt(null));

        lenient().when(pluginService.findById("plugin-1")).thenReturn(Mono.just(plugin));
        lenient().when(pluginExecutorHelper.getPluginExecutor(any())).thenReturn(Mono.just(pluginExecutor));
        lenient().when(featureFlagService.check(any())).thenReturn(Mono.just(false));
        lenient()
                .when(datasourceService.isEndpointBlockedForConnectionRequest(any()))
                .thenReturn(Mono.just(false));
        lenient().when(pluginExecutor.datasourceCreate(any())).thenAnswer(invocation -> {
            Sinks.One<Object> pendingConnection = Sinks.one();
            pendingConnections.add(pendingConnection);
            return pendingConnection.asMono();
        });
    }

    @AfterEach
    void tearDown() {
        VirtualTimeScheduler.reset();
        assertThat(unexpectedErrors).isEmpty();
    }

    @Test
    void should_createOneConnection_when_secondCallerArrivesDuringCreation() {
        // Given
        Object connection = new Object();
        AtomicReference<DatasourceContext<?>> first = new AtomicReference<>();
        AtomicReference<DatasourceContext<?>> second = new AtomicReference<>();
        requestContext(storageUpdatedAt(null), first);

        // When
        requestContext(storageUpdatedAt(null), second);
        completeConnection(0, connection);

        // Then
        assertThat(pendingConnections).hasSize(1);
        assertThat(first.get().getConnection()).isSameAs(connection);
        assertThat(second.get()).isSameAs(first.get());
        assertThat(service.datasourceContextMap.get(key)).isSameAs(first.get());
    }

    @Test
    void should_keepConnectionInMap_when_callerCancelsDuringCreation() {
        // Given
        Object connection = new Object();
        Disposable caller = requestContext(storageUpdatedAt(null), new AtomicReference<>());

        // When
        caller.dispose();
        completeConnection(0, connection);

        // Then
        assertThat(service.datasourceContextMap).containsKey(key);
        assertThat(service.datasourceContextMap.get(key).getConnection()).isSameAs(connection);
    }

    @Test
    void should_replaceOldConnection_when_datasourceIsSavedDuringCreation() {
        // Given
        Object oldConnection = new Object();
        Object newConnection = new Object();
        AtomicReference<DatasourceContext<?>> afterSave = new AtomicReference<>();
        requestContext(storageUpdatedAt(null), new AtomicReference<>());

        // When
        requestContext(storageUpdatedAt(Instant.now().plusSeconds(1)), afterSave);
        completeConnection(0, oldConnection);
        completeConnection(1, newConnection);

        // Then
        assertThat(afterSave.get().getConnection()).isSameAs(newConnection);
        assertThat(service.datasourceContextMap.get(key)).isSameAs(afterSave.get());
        verify(pluginExecutor).datasourceDestroy(oldConnection);
        verify(pluginExecutor, never()).datasourceDestroy(newConnection);
    }

    @Test
    void should_createNewConnection_when_previousCreationFailed() {
        // Given
        Object connection = new Object();
        AtomicReference<DatasourceContext<?>> retried = new AtomicReference<>();
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        requestContext(storageUpdatedAt(null), new AtomicReference<>(), firstError);
        pendingConnections.get(0).tryEmitError(new IllegalStateException("login failed"));
        scheduler.advanceTime();

        // When
        requestContext(storageUpdatedAt(null), retried);
        completeConnection(1, connection);

        // Then
        assertThat(firstError.get()).isInstanceOf(IllegalStateException.class).hasMessage("login failed");
        assertThat(retried.get().getConnection()).isSameAs(connection);
        assertThat(service.datasourceContextMap.get(key)).isSameAs(retried.get());
    }

    @Test
    void should_createNewConnection_when_pendingCreationUsesSettingsFromBeforeASave() {
        // Given
        Object oldConnection = new Object();
        Object newConnection = new Object();
        AtomicReference<DatasourceContext<?>> afterSave = new AtomicReference<>();
        Instant savedAt = Instant.now().minusSeconds(5);
        requestContext(storageUpdatedAt(savedAt.minusSeconds(60)), new AtomicReference<>());

        // When
        requestContext(storageUpdatedAt(savedAt), afterSave);
        completeConnection(0, oldConnection);
        completeConnection(1, newConnection);

        // Then
        assertThat(afterSave.get().getConnection()).isSameAs(newConnection);
        verify(pluginExecutor).datasourceDestroy(oldConnection);
    }

    @Test
    void should_replaceRegisteredConnection_when_itUsesSettingsFromBeforeASave() {
        // Given
        Object oldConnection = new Object();
        Object newConnection = new Object();
        AtomicReference<DatasourceContext<?>> afterSave = new AtomicReference<>();
        Instant savedAt = Instant.now().minusSeconds(5);
        requestContext(storageUpdatedAt(savedAt.minusSeconds(60)), new AtomicReference<>());
        completeConnection(0, oldConnection);

        // When
        requestContext(storageUpdatedAt(savedAt), afterSave);
        completeConnection(1, newConnection);

        // Then
        assertThat(afterSave.get().getConnection()).isSameAs(newConnection);
        verify(pluginExecutor).datasourceDestroy(oldConnection);
    }

    @Test
    void should_giveAllCallersTheNewConnection_when_itIsReadyBeforeTheReplacedOne() {
        // Given
        Object oldConnection = new Object();
        Object newConnection = new Object();
        AtomicReference<DatasourceContext<?>> beforeSave = new AtomicReference<>();
        AtomicReference<DatasourceContext<?>> afterSave = new AtomicReference<>();
        requestContext(storageUpdatedAt(null), beforeSave);
        requestContext(storageUpdatedAt(Instant.now().plusSeconds(1)), afterSave);

        // When
        completeConnection(1, newConnection);
        completeConnection(0, oldConnection);

        // Then
        assertThat(beforeSave.get()).isSameAs(afterSave.get());
        assertThat(service.datasourceContextMap.get(key)).isSameAs(afterSave.get());
        verify(pluginExecutor).datasourceDestroy(oldConnection);
        verify(pluginExecutor, never()).datasourceDestroy(newConnection);
    }

    @Test
    void should_giveReplacedCallerTheNewConnection_when_closingTheOldOneFails() {
        // Given
        Object oldConnection = new Object();
        Object newConnection = new Object();
        AtomicReference<DatasourceContext<?>> beforeSave = new AtomicReference<>();
        doThrow(new IllegalStateException("close failed")).when(pluginExecutor).datasourceDestroy(oldConnection);
        requestContext(storageUpdatedAt(null), beforeSave);
        requestContext(storageUpdatedAt(Instant.now().plusSeconds(1)), new AtomicReference<>());

        // When
        completeConnection(0, oldConnection);
        completeConnection(1, newConnection);

        // Then
        assertThat(beforeSave.get().getConnection()).isSameAs(newConnection);
    }

    @Test
    void should_closePendingConnection_when_datasourceIsInvalidatedDuringCreation() {
        // Given
        Object connection = new Object();
        AtomicReference<Throwable> error = new AtomicReference<>();
        requestContext(storageUpdatedAt(null), new AtomicReference<>(), error);

        // When
        invalidateContext();
        completeConnection(0, connection);

        // Then
        verify(pluginExecutor).datasourceDestroy(connection);
        assertThat(service.datasourceContextMap).doesNotContainKey(key);
        assertStaleConnectionError(error.get());
    }

    @Test
    void should_notRetryWithOldSettings_when_datasourceIsInvalidatedDuringCreation() {
        // Given
        AtomicReference<Throwable> error = new AtomicReference<>();
        service.retryOnce(storageUpdatedAt(null), context -> Mono.just(context.getConnection()))
                .subscribe(connection -> {}, error::set);
        scheduler.advanceTime();

        // When
        invalidateContext();
        completeConnection(0, new Object());

        // Then
        assertThat(pendingConnections).hasSize(1);
        assertStaleConnectionError(error.get());
    }

    @Test
    void should_keepPendingConnection_when_contextIsDeletedForARetry() {
        // Given
        Object connection = new Object();
        AtomicReference<DatasourceContext<?>> result = new AtomicReference<>();
        requestContext(storageUpdatedAt(null), result);

        // When
        service.deleteDatasourceContext(storageUpdatedAt(null)).subscribe();
        scheduler.advanceTime();
        completeConnection(0, connection);

        // Then
        assertThat(result.get().getConnection()).isSameAs(connection);
        verify(pluginExecutor, never()).datasourceDestroy(connection);
    }

    @Test
    void should_startNewCreation_when_pendingOneTakesTooLong() {
        // Given
        Object connection = new Object();
        AtomicReference<DatasourceContext<?>> result = new AtomicReference<>();
        requestContext(storageUpdatedAt(null), new AtomicReference<>());
        scheduler.advanceTimeBy(Duration.ofSeconds(61));

        // When
        requestContext(storageUpdatedAt(null), result);
        completeConnection(1, connection);

        // Then
        assertThat(result.get().getConnection()).isSameAs(connection);
        assertThat(service.datasourceContextMap.get(key)).isSameAs(result.get());
    }

    @Test
    void should_keepFirstReadyConnection_when_slowCreationsOverlap() {
        // Given
        Object slowConnection = new Object();
        Object secondConnection = new Object();
        AtomicReference<DatasourceContext<?>> first = new AtomicReference<>();
        AtomicReference<DatasourceContext<?>> second = new AtomicReference<>();
        requestContext(storageUpdatedAt(null), first);
        scheduler.advanceTimeBy(Duration.ofSeconds(61));
        requestContext(storageUpdatedAt(null), second);

        // When
        completeConnection(0, slowConnection);
        completeConnection(1, secondConnection);

        // Then
        assertThat(first.get().getConnection()).isSameAs(slowConnection);
        assertThat(second.get()).isSameAs(first.get());
        verify(pluginExecutor).datasourceDestroy(secondConnection);
        verify(pluginExecutor, never()).datasourceDestroy(slowConnection);
    }

    @Test
    void should_closeEveryPendingConnection_when_datasourceIsInvalidatedDuringOverlappingCreations() {
        // Given
        Object slowConnection = new Object();
        Object secondConnection = new Object();
        AtomicReference<Throwable> slowError = new AtomicReference<>();
        AtomicReference<Throwable> secondError = new AtomicReference<>();
        requestContext(storageUpdatedAt(null), new AtomicReference<>(), slowError);
        scheduler.advanceTimeBy(Duration.ofSeconds(61));
        requestContext(storageUpdatedAt(null), new AtomicReference<>(), secondError);

        // When
        invalidateContext();
        completeConnection(0, slowConnection);
        completeConnection(1, secondConnection);

        // Then
        verify(pluginExecutor).datasourceDestroy(slowConnection);
        verify(pluginExecutor).datasourceDestroy(secondConnection);
        assertThat(service.datasourceContextMap).doesNotContainKey(key);
        assertStaleConnectionError(slowError.get());
        assertStaleConnectionError(secondError.get());
    }

    @Test
    void should_consumeOneRateLimitToken_when_callersShareAFailedCreation() {
        // Given
        AtomicReference<Throwable> firstError = new AtomicReference<>();
        AtomicReference<Throwable> secondError = new AtomicReference<>();
        AppsmithPluginException loginFailure =
                new AppsmithPluginException(AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR, "login failed");
        lenient().when(datasourceService.consumeTokenIfAvailable(any())).thenReturn(Mono.just(true));
        requestContext(storageUpdatedAt(null), new AtomicReference<>(), firstError);
        requestContext(storageUpdatedAt(null), new AtomicReference<>(), secondError);

        // When
        pendingConnections.get(0).tryEmitError(loginFailure);
        scheduler.advanceTime();

        // Then
        assertThat(firstError.get()).isSameAs(loginFailure);
        assertThat(secondError.get()).isSameAs(loginFailure);
        verify(datasourceService, times(1)).consumeTokenIfAvailable(any());
    }

    @Test
    void should_blockEndpoint_when_failedCreationFindsNoRateLimitToken() {
        // Given
        AtomicReference<Throwable> error = new AtomicReference<>();
        lenient().when(datasourceService.consumeTokenIfAvailable(any())).thenReturn(Mono.just(false));
        lenient()
                .when(datasourceService.blockEndpointForConnectionRequest(any()))
                .thenReturn(Mono.just(true));
        requestContext(storageUpdatedAt(null), new AtomicReference<>(), error);

        // When
        failConnection(0);

        // Then
        assertThat(error.get())
                .isInstanceOfSatisfying(AppsmithException.class, exception -> assertThat(exception.getError())
                        .isEqualTo(AppsmithError.TOO_MANY_FAILED_DATASOURCE_CONNECTION_REQUESTS));
    }

    @Test
    void should_returnCreationError_when_rateLimitCheckReturnsNothing() {
        // Given
        AtomicReference<Throwable> error = new AtomicReference<>();
        lenient().when(datasourceService.consumeTokenIfAvailable(any())).thenReturn(Mono.empty());
        requestContext(storageUpdatedAt(null), new AtomicReference<>(), error);

        // When
        failConnection(0);

        // Then
        assertThat(error.get()).isInstanceOf(AppsmithPluginException.class).hasMessageContaining("login failed");
    }

    @Test
    void should_sharePendingCreation_when_shareTimeIsNotOver() {
        // Given
        requestContext(storageUpdatedAt(null), new AtomicReference<>());
        scheduler.advanceTimeBy(Duration.ofSeconds(59));

        // When
        requestContext(storageUpdatedAt(null), new AtomicReference<>());

        // Then
        assertThat(pendingConnections).hasSize(1);
    }

    @Test
    void should_keepConnection_when_updatedAtDiffersOnlyBelowMilliseconds() {
        // Given
        Object connection = new Object();
        AtomicReference<DatasourceContext<?>> result = new AtomicReference<>();
        Instant savedAt = Instant.parse("2026-01-01T00:00:00.123Z");
        requestContext(storageUpdatedAt(savedAt), new AtomicReference<>());
        completeConnection(0, connection);

        // When
        requestContext(storageUpdatedAt(savedAt.plusNanos(456_000)), result);

        // Then
        assertThat(pendingConnections).hasSize(1);
        assertThat(result.get().getConnection()).isSameAs(connection);
    }

    @Test
    void should_replaceConnection_when_settingsWithoutSaveTimeAreUpdatedInTheMillisecondOfItsCreation() {
        // Given
        Object oldConnection = new Object();
        Instant createdAt = Instant.parse("2026-01-01T00:00:00.123Z");
        requestContext(storageUpdatedAt(null), new AtomicReference<>());
        completeConnection(0, oldConnection);
        service.datasourceContextMap.get(key).setCreationTime(createdAt);

        // When
        requestContext(storageUpdatedAt(createdAt.plusNanos(456_000)), new AtomicReference<>());

        // Then
        assertThat(pendingConnections).hasSize(2);
        verify(pluginExecutor).datasourceDestroy(oldConnection);
    }

    @Test
    void should_closeRegisteredConnection_when_datasourceIsInvalidated() {
        // Given
        Object connection = new Object();
        requestContext(storageUpdatedAt(null), new AtomicReference<>());
        completeConnection(0, connection);

        // When
        invalidateContext();

        // Then
        verify(pluginExecutor).datasourceDestroy(connection);
        assertThat(service.datasourceContextMap).doesNotContainKey(key);
    }

    /**
     * A creation that starts after the invalidation can register its connection as soon as the monitor is free, and that
     * connection must stay open. The plugin lookup directly follows the choice of the context to close.
     */
    @Test
    void should_chooseConnectionToCloseUnderTheMonitor_when_datasourceIsInvalidated() {
        // Given
        requestContext(storageUpdatedAt(null), new AtomicReference<>());
        completeConnection(0, new Object());
        Object monitor = service.datasourceContextSynchronizationMonitorMap.get(key);
        List<Boolean> isMonitorHeld = new ArrayList<>();
        when(pluginService.findById("plugin-1")).thenAnswer(invocation -> {
            isMonitorHeld.add(Thread.holdsLock(monitor));
            return Mono.just(plugin);
        });

        // When
        invalidateContext();

        // Then
        assertThat(isMonitorHeld).containsExactly(true);
    }

    /**
     * A registered context without a monitor stands for a first creation that registers its connection just after the
     * invalidation found no monitor.
     */
    @Test
    void should_keepFirstConnection_when_itIsRegisteredDuringAnInvalidation() {
        // Given
        DatasourceContext<Object> firstContext = new DatasourceContext<>();
        firstContext.setConnection(new Object());
        service.datasourceContextMap.put(key, firstContext);

        // When
        invalidateContext();

        // Then
        verify(pluginExecutor, never()).datasourceDestroy(any());
        assertThat(service.datasourceContextMap.get(key)).isSameAs(firstContext);
    }

    @Test
    void should_giveNewCallerItsOwnConnection_when_pendingCreationWasInvalidated() {
        // Given
        Object newConnection = new Object();
        AtomicReference<DatasourceContext<?>> result = new AtomicReference<>();
        requestContext(storageUpdatedAt(null), new AtomicReference<>());
        invalidateContext();

        // When
        requestContext(storageUpdatedAt(null), result);
        completeConnection(0, new Object());
        completeConnection(1, newConnection);

        // Then
        assertThat(result.get().getConnection()).isSameAs(newConnection);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_closeSlowConnection_when_datasourceIsInvalidatedAfterOverlappingCreationEnded(
            boolean isSecondCreationSuccessful) {
        // Given
        Object slowConnection = new Object();
        AtomicReference<Throwable> slowError = new AtomicReference<>();
        startSlowCreationAndEndSecondOne(isSecondCreationSuccessful, slowError);

        // When
        invalidateContext();
        completeConnection(0, slowConnection);

        // Then
        verify(pluginExecutor).datasourceDestroy(slowConnection);
        assertThat(service.datasourceContextMap).doesNotContainKey(key);
        assertStaleConnectionError(slowError.get());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void should_useNewSettings_when_slowConnectionIsReadyBeforeTheOneCreatedAfterASave(
            boolean isSecondCreationSuccessful) {
        // Given
        Object slowConnection = new Object();
        Object newConnection = new Object();
        AtomicReference<DatasourceContext<?>> afterSave = new AtomicReference<>();
        AtomicReference<Throwable> slowError = new AtomicReference<>();
        startSlowCreationAndEndSecondOne(isSecondCreationSuccessful, slowError);

        // When
        requestContext(storageUpdatedAt(Instant.now().plusSeconds(1)), afterSave);
        completeConnection(0, slowConnection);
        completeConnection(2, newConnection);

        // Then
        assertThat(slowError.get()).isNull();
        assertThat(afterSave.get().getConnection()).isSameAs(newConnection);
        verify(pluginExecutor).datasourceDestroy(slowConnection);
        verify(pluginExecutor, never()).datasourceDestroy(newConnection);
    }

    @ParameterizedTest
    @ValueSource(strings = {PluginConstants.PackageName.REST_API_PLUGIN, PluginConstants.PackageName.GRAPHQL_PLUGIN})
    void should_createConnectionPerCaller_when_pluginContextIsNotCached(String packageName) {
        // Given
        plugin.setPackageName(packageName);
        requestContext(storageUpdatedAt(null), new AtomicReference<>());

        // When
        requestContext(storageUpdatedAt(null), new AtomicReference<>());

        // Then
        assertThat(pendingConnections).hasSize(2);
    }

    @Test
    void should_createAgain_when_previousCreationReturnedNoConnection() {
        // Given
        AtomicReference<DatasourceContext<?>> withoutConnection = new AtomicReference<>();
        requestContext(storageUpdatedAt(null), withoutConnection);
        pendingConnections.get(0).tryEmitEmpty();
        scheduler.advanceTime();

        // When
        requestContext(storageUpdatedAt(null), new AtomicReference<>());

        // Then
        assertThat(withoutConnection.get().getConnection()).isNull();
        assertThat(pendingConnections).hasSize(2);
    }

    @Test
    void should_keepPendingConnection_when_saveMessageIsForItsSettings() {
        // Given
        Object connection = new Object();
        AtomicReference<DatasourceContext<?>> result = new AtomicReference<>();
        Instant savedAt = Instant.parse("2026-01-01T00:00:00.123Z");
        requestContext(storageUpdatedAt(savedAt), result);

        // When
        invalidateContextAfterSave(savedAt);
        completeConnection(0, connection);

        // Then
        assertThat(result.get().getConnection()).isSameAs(connection);
        assertThat(service.datasourceContextMap).containsKey(key);
        verify(pluginExecutor, never()).datasourceDestroy(connection);
    }

    @Test
    void should_keepRegisteredConnection_when_saveMessageIsForItsSettings() {
        // Given
        Object connection = new Object();
        Instant savedAt = Instant.parse("2026-01-01T00:00:00.123Z");
        requestContext(storageUpdatedAt(savedAt), new AtomicReference<>());
        completeConnection(0, connection);

        // When
        invalidateContextAfterSave(savedAt);

        // Then
        assertThat(service.datasourceContextMap).containsKey(key);
        verify(pluginExecutor, never()).datasourceDestroy(connection);
    }

    // A save on a server whose clock runs behind can have the earlier time.
    @ParameterizedTest
    @ValueSource(longs = {1, -1})
    void should_closeConnections_when_saveMessageIsForOtherSettings(long millisAfterCurrentSettings) {
        // Given
        Object registeredConnection = new Object();
        Object pendingConnection = new Object();
        AtomicReference<Throwable> pendingError = new AtomicReference<>();
        Instant currentSettings = Instant.parse("2026-01-01T00:00:00.123Z");
        Instant savedAt = currentSettings.plusMillis(millisAfterCurrentSettings);
        requestContext(storageUpdatedAt(currentSettings), new AtomicReference<>());
        completeConnection(0, registeredConnection);

        // When
        invalidateContextAfterSave(savedAt);
        requestContext(storageUpdatedAt(currentSettings), new AtomicReference<>(), pendingError);
        invalidateContextAfterSave(savedAt);
        completeConnection(1, pendingConnection);

        // Then
        verify(pluginExecutor).datasourceDestroy(registeredConnection);
        verify(pluginExecutor).datasourceDestroy(pendingConnection);
        assertThat(service.datasourceContextMap).doesNotContainKey(key);
        assertStaleConnectionError(pendingError.get());
    }

    @Test
    void should_closeConnection_when_saveMessageHasNoTime() {
        // Given
        Object connection = new Object();
        requestContext(storageUpdatedAt(null), new AtomicReference<>());
        completeConnection(0, connection);

        // When
        invalidateContextAfterSave(null);

        // Then
        verify(pluginExecutor).datasourceDestroy(connection);
    }

    private void invalidateContextAfterSave(Instant savedAt) {
        verifyCompletes(service.invalidateDatasourceContextAfterSave(storageUpdatedAt(savedAt)));
    }

    private void startSlowCreationAndEndSecondOne(
            boolean isSecondCreationSuccessful, AtomicReference<Throwable> slowError) {
        lenient().when(datasourceService.consumeTokenIfAvailable(any())).thenReturn(Mono.just(true));
        Instant savedAt = Instant.now().minusSeconds(60);
        AtomicReference<DatasourceContext<?>> second = new AtomicReference<>();
        AtomicReference<Throwable> secondError = new AtomicReference<>();
        requestContext(storageUpdatedAt(savedAt), new AtomicReference<>(), slowError);
        scheduler.advanceTimeBy(Duration.ofSeconds(61));
        requestContext(storageUpdatedAt(savedAt), second, secondError);
        if (isSecondCreationSuccessful) {
            Object secondConnection = new Object();
            completeConnection(1, secondConnection);
            assertThat(second.get().getConnection()).isSameAs(secondConnection);
        } else {
            failConnection(1);
            assertThat(secondError.get())
                    .isInstanceOf(AppsmithPluginException.class)
                    .hasMessageContaining("login failed");
        }
    }

    private void failConnection(int index) {
        pendingConnections
                .get(index)
                .tryEmitError(new AppsmithPluginException(
                        AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR, "login failed"));
        scheduler.advanceTime();
    }

    private void assertStaleConnectionError(Throwable error) {
        assertThat(error).isInstanceOfSatisfying(AppsmithPluginException.class, exception -> {
            assertThat(exception.getError()).isEqualTo(AppsmithPluginError.STALE_CONNECTION_ERROR);
            assertThat(exception.getDownstreamErrorMessage())
                    .isEqualTo("The datasource changed while its connection was being created. Please try again.");
        });
    }

    private void invalidateContext() {
        verifyCompletes(service.invalidateDatasourceContext(storageUpdatedAt(null)));
    }

    private void verifyCompletes(Mono<?> invalidation) {
        StepVerifier.create(invalidation.then())
                .then(scheduler::advanceTime)
                .expectComplete()
                .verify(Duration.ofSeconds(5));
    }

    private DatasourceStorage storageUpdatedAt(Instant updatedAt) {
        DatasourceStorage datasourceStorage = new DatasourceStorage();
        datasourceStorage.setDatasourceId("ds-1");
        datasourceStorage.setEnvironmentId("env-1");
        datasourceStorage.setPluginId("plugin-1");
        datasourceStorage.setDatasourceConfiguration(new DatasourceConfiguration());
        datasourceStorage.setUpdatedAt(updatedAt);
        return datasourceStorage;
    }

    /** Fails the test if the request fails. Pass a {@code failure} reference to check an expected error. */
    private Disposable requestContext(
            DatasourceStorage datasourceStorage, AtomicReference<DatasourceContext<?>> result) {
        return subscribeToContext(datasourceStorage, result::set, unexpectedErrors::add);
    }

    private Disposable requestContext(
            DatasourceStorage datasourceStorage,
            AtomicReference<DatasourceContext<?>> result,
            AtomicReference<Throwable> failure) {
        return subscribeToContext(datasourceStorage, result::set, failure::set);
    }

    private Disposable subscribeToContext(
            DatasourceStorage datasourceStorage,
            Consumer<DatasourceContext<?>> onResult,
            Consumer<Throwable> onFailure) {
        Disposable caller =
                service.getDatasourceContext(datasourceStorage, plugin).subscribe(onResult, onFailure);
        scheduler.advanceTime();
        return caller;
    }

    private void completeConnection(int index, Object connection) {
        assertThat(pendingConnections).hasSizeGreaterThan(index);
        pendingConnections.get(index).tryEmitValue(connection);
        scheduler.advanceTime();
    }
}
