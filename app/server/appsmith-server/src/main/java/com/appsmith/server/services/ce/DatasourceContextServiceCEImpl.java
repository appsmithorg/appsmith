package com.appsmith.server.services.ce;

import com.appsmith.external.constants.PluginConstants;
import com.appsmith.external.dtos.ExecutePluginDTO;
import com.appsmith.external.dtos.RemoteDatasourceDTO;
import com.appsmith.external.enums.FeatureFlagEnum;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.exceptions.pluginExceptions.StaleConnectionException;
import com.appsmith.external.models.DatasourceStorage;
import com.appsmith.external.models.UpdatableConnection;
import com.appsmith.external.plugins.PluginExecutor;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.datasources.base.DatasourceService;
import com.appsmith.server.datasourcestorages.base.DatasourceStorageService;
import com.appsmith.server.domains.DatasourceContext;
import com.appsmith.server.domains.DatasourceContextIdentifier;
import com.appsmith.server.domains.DatasourcePluginContext;
import com.appsmith.server.domains.Plugin;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.PluginExecutorHelper;
import com.appsmith.server.plugins.base.PluginService;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.services.FeatureFlagService;
import com.appsmith.server.solutions.DatasourcePermission;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.RemovalListener;
import com.google.common.cache.RemovalNotification;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static java.lang.Boolean.FALSE;
import static java.lang.Boolean.TRUE;

@Slf4j
public class DatasourceContextServiceCEImpl implements DatasourceContextServiceCE {

    // DatasourceContextIdentifier contains datasourceId & environmentId which is mapped to DatasourceContext
    protected final Map<DatasourceContextIdentifier, Mono<DatasourceContext<Object>>> datasourceContextMonoMap;
    protected final Map<DatasourceContextIdentifier, Object> datasourceContextSynchronizationMonitorMap;
    protected final Map<DatasourceContextIdentifier, DatasourceContext<?>> datasourceContextMap;

    /**
     * The latest context per key whose connection is still being created. Callers that arrive in that window share the
     * pending creation. Lookups and registration hold the monitor of the key. The cleanup of a creation that ended
     * without a connection does not: it removes only its own entry.
     */
    private final Map<DatasourceContextIdentifier, PendingDatasourceContext> pendingDatasourceContextMap =
            new ConcurrentHashMap<>();

    /**
     * This cache is used to store the datasource context for a limited time and a limited max number of connections and
     * then destroy the least recently used connection. The cleanup process is triggered when the cache is accessed and
     * either the time limit or the max connections are reached.
     * The purpose of this is to prevent the large number of open dangling connections to the movies mockDB.
     * The removalListener method is called when the connection is removed from the cache.
     */
    protected final Cache<DatasourceContextIdentifier, DatasourcePluginContext> datasourcePluginContextMapLRUCache =
            CacheBuilder.newBuilder()
                    .removalListener(createRemovalListener())
                    .expireAfterAccess(2, TimeUnit.HOURS)
                    .maximumSize(300) // caches most recently used 300 mock connections per pod
                    .build();

    /**
     * The settings generation per key. A creation registers its connection only when the generation is still the one it
     * started with. Guarded by the monitor of the key.
     */
    private final Map<DatasourceContextIdentifier, SettingsGeneration> settingsGenerationMap =
            new ConcurrentHashMap<>();

    /**
     * How long callers share one pending creation. After that, a new caller starts its own, so a creation that never
     * ends does not hold up the datasource.
     */
    private static final Duration MAX_PENDING_CREATION_SHARE_TIME = Duration.ofSeconds(60);

    private final DatasourceService datasourceService;
    private final DatasourceStorageService datasourceStorageService;
    private final PluginService pluginService;
    private final PluginExecutorHelper pluginExecutorHelper;
    private final ConfigService configService;
    private final DatasourcePermission datasourcePermission;
    private final FeatureFlagService featureFlagService;

    private final AppsmithException TOO_MANY_REQUESTS_EXCEPTION =
            new AppsmithException(AppsmithError.TOO_MANY_FAILED_DATASOURCE_CONNECTION_REQUESTS);

    @Autowired
    public DatasourceContextServiceCEImpl(
            @Lazy DatasourceService datasourceService,
            DatasourceStorageService datasourceStorageService,
            PluginService pluginService,
            PluginExecutorHelper pluginExecutorHelper,
            ConfigService configService,
            DatasourcePermission datasourcePermission,
            FeatureFlagService featureFlagService) {
        this.datasourceService = datasourceService;
        this.datasourceStorageService = datasourceStorageService;
        this.pluginService = pluginService;
        this.pluginExecutorHelper = pluginExecutorHelper;
        this.datasourceContextMap = new ConcurrentHashMap<>();
        this.datasourceContextMonoMap = new ConcurrentHashMap<>();
        this.datasourceContextSynchronizationMonitorMap = new ConcurrentHashMap<>();
        this.configService = configService;
        this.datasourcePermission = datasourcePermission;
        this.featureFlagService = featureFlagService;
    }

    private RemovalListener<DatasourceContextIdentifier, DatasourcePluginContext> createRemovalListener() {
        return (RemovalNotification<DatasourceContextIdentifier, DatasourcePluginContext> removalNotification) -> {
            handleRemoval(removalNotification);
        };
    }

    private Object getConnectionFromDatasourceContextMap(DatasourceContextIdentifier datasourceContextIdentifier) {
        return this.datasourceContextMap.containsKey(datasourceContextIdentifier)
                        && this.datasourceContextMap.get(datasourceContextIdentifier) != null
                ? this.datasourceContextMap.get(datasourceContextIdentifier).getConnection()
                : null;
    }

    private void handleRemoval(
            RemovalNotification<DatasourceContextIdentifier, DatasourcePluginContext> removalNotification) {
        final DatasourceContextIdentifier datasourceContextIdentifier = removalNotification.getKey();
        final DatasourcePluginContext datasourcePluginContext = removalNotification.getValue();

        log.debug(
                "Removing Datasource Context from cache and closing the open connection for DatasourceId: {} and environmentId: {}",
                datasourceContextIdentifier.getDatasourceId(),
                datasourceContextIdentifier.getEnvironmentId());
        log.info("LRU Cache Size after eviction: {}", datasourcePluginContextMapLRUCache.size());

        // Close connection and remove entry from both cache maps
        final Object connection = getConnectionFromDatasourceContextMap(datasourceContextIdentifier);

        Mono<Plugin> pluginMono =
                pluginService.findById(datasourcePluginContext.getPluginId()).cache();
        if (connection != null) {
            pluginExecutorHelper
                    .getPluginExecutor(pluginMono)
                    // datasourceDestroy blocks for pooled plugins (it closes the pool). Keep that off the I/O thread
                    // that
                    // delivered the executor.
                    .publishOn(Schedulers.boundedElastic())
                    .flatMap(pluginExecutor -> Mono.fromRunnable(() -> pluginExecutor.datasourceDestroy(connection)))
                    .onErrorResume(e -> {
                        log.error("Error destroying stale datasource connection", e);
                        return Mono.empty();
                    })
                    .subscribe(); // Trigger the execution
        }
        // Remove the entries from both maps
        datasourceContextMonoMap.remove(datasourceContextIdentifier);
        datasourceContextMap.remove(datasourceContextIdentifier);
    }

    /**
     * This method defines a critical section that can be executed only by one thread at a time per datasource id - i
     * .e. if two threads want to create datasource for different datasource ids then they would not be synchronized.
     * Earlier multiple threads could subscribe to a publisher that created connection to a datasource - which
     * resulted in a data race condition resulting in multiple orphan connections.
     * Ref: https://github.com/appsmithorg/appsmith/issues/14117
     * This method caches the result from the source publisher and forces concurrent subscriptions to re-use the cached
     * value. Hence, even if multiple threads subscribe to the same source publisher they get the pre-computed cached
     * value instead of creating a new connection for each subscription of the source publisher.
     *
     * @param datasourceStorage           - datasource storage for which a new datasource context / connection needs to be created
     * @param plugin
     * @param pluginExecutor              - plugin executor associated with the datasource's plugin
     * @param monitor                     - unique monitor object per datasource id. Lock is acquired on this monitor object.
     * @param datasourceContextIdentifier - key for the datasourceContextMaps.
     * @return a cached source publisher which upon subscription produces / returns the latest datasource context /
     * connection.
     */
    public Mono<DatasourceContext<Object>> getCachedDatasourceContextMono(
            DatasourceStorage datasourceStorage,
            Plugin plugin,
            PluginExecutor<Object> pluginExecutor,
            Object monitor,
            DatasourceContextIdentifier datasourceContextIdentifier) {

        return Mono.fromCallable(() -> {
                    synchronized (monitor) {
                        /* Destroy any connection that is stale or in error state to free up resource */
                        final boolean isStale = getIsStale(datasourceStorage, datasourceContextIdentifier);
                        final boolean isInErrorState = getIsInErrorState(datasourceContextIdentifier);

                        if (isStale || isInErrorState) {
                            final Object connection = datasourceContextMap
                                    .get(datasourceContextIdentifier)
                                    .getConnection();
                            if (connection != null) {
                                try {
                                    // Basically remove entry from both cache maps
                                    pluginExecutor.datasourceDestroy(connection);
                                } catch (Exception e) {
                                    log.info(
                                            Thread.currentThread().getName()
                                                    + ": Error destroying stale datasource connection",
                                            e);
                                }
                            }
                            datasourceContextMonoMap.remove(datasourceContextIdentifier);
                            datasourceContextMap.remove(datasourceContextIdentifier);
                            log.info(
                                    "Invalidating the LRU cache entry for datasource id {}, environment id {} as the connection is stale or in error state",
                                    datasourceContextIdentifier.getDatasourceId(),
                                    datasourceContextIdentifier.getEnvironmentId());
                            datasourcePluginContextMapLRUCache.invalidate(datasourceContextIdentifier);
                        }

                        final boolean isCacheable =
                                datasourceContextIdentifier.isKeyValid() && shouldCacheContextForThisPlugin(plugin);
                        final PendingDatasourceContext existingPendingContext =
                                isCacheable ? pendingDatasourceContextMap.get(datasourceContextIdentifier) : null;
                        final SettingsGeneration settingsGeneration = isCacheable
                                ? settingsGenerationMap.computeIfAbsent(
                                        datasourceContextIdentifier, k -> new SettingsGeneration())
                                : new SettingsGeneration();
                        final boolean isPendingContextOutdated = existingPendingContext != null
                                && isUpdatedAfterCreation(datasourceStorage, existingPendingContext.context);
                        if (isStale
                                || isPendingContextOutdated
                                || isAfterInMillis(
                                        datasourceStorage.getUpdatedAt(), settingsGeneration.datasourceUpdatedAt)) {
                            settingsGeneration.number++;
                            settingsGeneration.datasourceUpdatedAt = datasourceStorage.getUpdatedAt();
                        }

                        /*
                         * If a publisher with cached value already exists then return it. Please note that even if this publisher is
                         * evaluated multiple times the actual datasource creation will only happen once and get cached and the same
                         * value would directly be returned to further evaluations / subscriptions.
                         */
                        if (datasourceContextIdentifier.getDatasourceId() != null
                                && datasourceContextMonoMap.get(datasourceContextIdentifier) != null) {
                            log.debug(
                                    Thread.currentThread().getName()
                                            + ": Cached resource context mono exists for datasource id {}, environment id {}. Returning the same.",
                                    datasourceContextIdentifier.getDatasourceId(),
                                    datasourceContextIdentifier.getEnvironmentId());
                            // Accessing the LRU cache to update the last accessed time
                            datasourcePluginContextMapLRUCache.getIfPresent(datasourceContextIdentifier);
                            return datasourceContextMonoMap.get(datasourceContextIdentifier);
                        }

                        final boolean isPendingContextCurrent = existingPendingContext != null
                                && existingPendingContext.generationNumber == settingsGeneration.number;
                        if (isPendingContextCurrent && !existingPendingContext.isShareTimeOver()) {
                            log.debug(
                                    "Connection creation is pending for datasource id {}, environment id {}. Sharing it.",
                                    datasourceContextIdentifier.getDatasourceId(),
                                    datasourceContextIdentifier.getEnvironmentId());
                            return existingPendingContext.contextMono;
                        }
                        if (isPendingContextCurrent) {
                            log.warn(
                                    "Connection creation for datasource id {}, environment id {} is still pending after {} seconds. Starting another one.",
                                    datasourceContextIdentifier.getDatasourceId(),
                                    datasourceContextIdentifier.getEnvironmentId(),
                                    MAX_PENDING_CREATION_SHARE_TIME.toSeconds());
                        }

                        /* Create a fresh datasource context */
                        final DatasourceContext<Object> datasourceContext = new DatasourceContext<>();
                        datasourceContext.setDatasourceUpdatedAt(datasourceStorage.getUpdatedAt());
                        final PendingDatasourceContext pendingContext =
                                new PendingDatasourceContext(datasourceContext, settingsGeneration.number);

                        // Feature flagging implementation is added here as a potential fix to dynamoDB query timeouts
                        // problem
                        // This is a temporary fix and will be removed once we get the confirmation from the user that
                        // issue is resolved
                        // Even if the issue is not resolved, we will know that fix does not work and hence will be
                        // removing the code in any case
                        // https://github.com/appsmithorg/appsmith/issues/39426 Created task here to remove this flag
                        // This implementation ensures that none of the existing plugins have any impact due to feature
                        // flagging, hence if else condition
                        Mono<Object> connectionMono = featureFlagService
                                .check(FeatureFlagEnum.release_dynamodb_connection_time_to_live_enabled)
                                .flatMap(isDynamoDBConnectionTimeToLiveEnabled -> {
                                    if (isDynamoDBConnectionTimeToLiveEnabled) {
                                        return pluginExecutor.datasourceCreate(
                                                datasourceStorage.getDatasourceConfiguration(), true);
                                    } else {
                                        return pluginExecutor.datasourceCreate(
                                                datasourceStorage.getDatasourceConfiguration());
                                    }
                                });

                        // The connection is registered upstream of cache(), which keeps running when a caller cancels.
                        // A connection that finishes after its caller left is therefore still tracked.
                        pendingContext.contextMono = connectionMono
                                // Counted once per creation, however many callers share it.
                                .onErrorResume(
                                        AppsmithPluginException.class,
                                        error -> countFailedConnection(datasourceStorage, error))
                                .flatMap(connection -> {
                                    datasourceContext.setConnection(connection);
                                    if (isCacheable) {
                                        final Mono<DatasourceContext<Object>> contextToUseInstead = registerConnection(
                                                datasourceStorage,
                                                plugin,
                                                monitor,
                                                datasourceContextIdentifier,
                                                pendingContext);
                                        if (contextToUseInstead != null) {
                                            return destroyUnusedConnection(
                                                            pluginExecutor, connection, datasourceContextIdentifier)
                                                    .then(contextToUseInstead);
                                        }
                                    }
                                    return updateDatasourceAndSetAuthentication(connection, datasourceStorage)
                                            .thenReturn(datasourceContext);
                                })
                                /* When a connection object doesn't make sense for the plugin, we get an empty mono
                                and we just return the context object as is. */
                                .defaultIfEmpty(datasourceContext)
                                // Runs before the result reaches the callers, so a retry after a failure starts afresh.
                                .doOnTerminate(() ->
                                        pendingDatasourceContextMap.remove(datasourceContextIdentifier, pendingContext))
                                .cache(); /* Cache the value so that further evaluations don't result in new connections */

                        if (isCacheable) {
                            pendingDatasourceContextMap.put(datasourceContextIdentifier, pendingContext);
                        }
                        return pendingContext.contextMono;
                    }
                })
                .flatMap(obj -> obj)
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * Moves a pending context to the context maps once its connection exists. The connection is not registered when the
     * datasource was saved or deleted during the creation, or when an overlapping creation finished first.
     *
     * @return null when the context was registered. Otherwise the context its callers must use instead, and the caller of
     * this method must destroy the connection.
     */
    private Mono<DatasourceContext<Object>> registerConnection(
            DatasourceStorage datasourceStorage,
            Plugin plugin,
            Object monitor,
            DatasourceContextIdentifier datasourceContextIdentifier,
            PendingDatasourceContext pendingContext) {
        synchronized (monitor) {
            pendingDatasourceContextMap.remove(datasourceContextIdentifier, pendingContext);

            final Mono<DatasourceContext<Object>> registeredContextMono =
                    datasourceContextMonoMap.get(datasourceContextIdentifier);
            if (registeredContextMono != null) {
                return registeredContextMono;
            }
            if (pendingContext.generationNumber != settingsGenerationMap.get(datasourceContextIdentifier).number) {
                final PendingDatasourceContext newerPendingContext =
                        pendingDatasourceContextMap.get(datasourceContextIdentifier);
                // A StaleConnectionException would make the callers retry with the old settings they still hold.
                return newerPendingContext != null
                        ? newerPendingContext.contextMono
                        : Mono.error(new AppsmithPluginException(
                                AppsmithPluginError.STALE_CONNECTION_ERROR,
                                "The datasource changed while its connection was being created. Please try again."));
            }

            datasourceContextMap.put(datasourceContextIdentifier, pendingContext.context);
            datasourceContextMonoMap.put(datasourceContextIdentifier, pendingContext.contextMono);

            if (TRUE.equals(datasourceStorage.getIsMock())
                    && PluginConstants.PackageName.MONGO_PLUGIN.equals(plugin.getPackageName())) {
                log.info("Datasource is a mock mongo DB. Adding the connection to LRU cache!");
                DatasourcePluginContext<Object> datasourcePluginContext = new DatasourcePluginContext<>();
                datasourcePluginContext.setConnection(pendingContext.context.getConnection());
                datasourcePluginContext.setPluginId(plugin.getId());
                datasourcePluginContextMapLRUCache.put(datasourceContextIdentifier, datasourcePluginContext);
                log.info("LRU Cache Size after adding: {}", datasourcePluginContextMapLRUCache.size());
            }
            return null;
        }
    }

    private Mono<Void> destroyUnusedConnection(
            PluginExecutor<Object> pluginExecutor,
            Object connection,
            DatasourceContextIdentifier datasourceContextIdentifier) {
        return Mono.<Void>fromRunnable(() -> {
                    log.info(
                            "Closing a new connection that is not needed any more for datasource id {}, environment id {}.",
                            datasourceContextIdentifier.getDatasourceId(),
                            datasourceContextIdentifier.getEnvironmentId());
                    pluginExecutor.datasourceDestroy(connection);
                })
                // datasourceDestroy blocks for pooled plugins (it closes the pool).
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(error -> {
                    log.error(
                            "Error closing an unused connection for datasource id {}, environment id {}.",
                            datasourceContextIdentifier.getDatasourceId(),
                            datasourceContextIdentifier.getEnvironmentId(),
                            error);
                    return Mono.empty();
                });
    }

    /**
     * Counts a failed connection against the rate limit of the endpoint, and blocks the endpoint when the limit is
     * reached.
     *
     * @return the error the callers receive
     */
    private Mono<Object> countFailedConnection(DatasourceStorage datasourceStorage, AppsmithPluginException error) {
        return datasourceService
                .consumeTokenIfAvailable(datasourceStorage)
                .flatMap(wasTokenAvailable -> {
                    if (wasTokenAvailable) {
                        return Mono.error(error);
                    }
                    // This will block the datasource connection for next 5 minutes, as bucket has been exhausted, and
                    // return too many requests response
                    return datasourceService
                            .blockEndpointForConnectionRequest(datasourceStorage)
                            .flatMap(isAdded -> Mono.error(
                                    isAdded
                                            ? TOO_MANY_REQUESTS_EXCEPTION
                                            : new AppsmithException(
                                                    AppsmithError.DATASOURCE_CONNECTION_RATE_LIMIT_BLOCKING_FAILED)));
                })
                .switchIfEmpty(Mono.error(error));
    }

    /**
     * determines whether we should cache context for given plugin
     * it gives false if plugin is rest-api or graph-ql
     * @param plugin
     * @return
     */
    public boolean shouldCacheContextForThisPlugin(Plugin plugin) {
        // !(a || b) => (!a) & (!b)
        return !PluginConstants.PackageName.REST_API_PLUGIN.equals(plugin.getPackageName())
                && !PluginConstants.PackageName.GRAPHQL_PLUGIN.equals(plugin.getPackageName());
    }

    public Mono<Object> updateDatasourceAndSetAuthentication(Object connection, DatasourceStorage datasourceStorage) {
        Mono<DatasourceStorage> datasourceStorageMono = Mono.just(datasourceStorage);
        if (connection instanceof UpdatableConnection updatableConnection) {
            datasourceStorage.setUpdatedAt(Instant.now());
            datasourceStorage
                    .getDatasourceConfiguration()
                    .setAuthentication(updatableConnection.getAuthenticationDTO(
                            datasourceStorage.getDatasourceConfiguration().getAuthentication()));
            datasourceStorageMono = datasourceStorageService.updateDatasourceStorage(
                    datasourceStorage, datasourceStorage.getEnvironmentId(), FALSE, false);
        }
        return datasourceStorageMono.thenReturn(connection);
    }

    protected Mono<DatasourceContext<Object>> createNewDatasourceContext(
            DatasourceStorage datasourceStorage, DatasourceContextIdentifier datasourceContextIdentifier) {
        log.debug("Datasource context doesn't exist. Creating connection.");
        Mono<Plugin> pluginMono =
                pluginService.findById(datasourceStorage.getPluginId()).cache();

        return pluginMono
                .zipWith(pluginExecutorHelper.getPluginExecutor(pluginMono))
                .flatMap(tuple2 -> {
                    Plugin plugin = tuple2.getT1();
                    PluginExecutor<Object> pluginExecutor = tuple2.getT2();

                    return getDatasourceContextMono(
                            datasourceStorage, datasourceContextIdentifier, plugin, pluginExecutor);
                });
    }

    private Mono<DatasourceContext<Object>> getDatasourceContextMono(
            DatasourceStorage datasourceStorage,
            DatasourceContextIdentifier datasourceContextIdentifier,
            Plugin plugin,
            PluginExecutor<Object> pluginExecutor) {

        return Mono.fromCallable(() -> {

                    /**
                     * Keep one monitor object against each datasource id. The synchronized method
                     * `getCachedDatasourceContextMono` would then acquire lock on the monitor object which is unique
                     * for each datasourceId hence ensuring that if competing threads want to create datasource context
                     * on different datasource id then they are not blocked on each other and can run concurrently.
                     * Only threads that want to create a new datasource context on the same datasource id would be
                     * synchronized.
                     */
                    Object monitor = new Object();
                    if (datasourceContextIdentifier.isKeyValid()) {
                        if (datasourceContextSynchronizationMonitorMap.get(datasourceContextIdentifier) == null) {
                            synchronized (this) {
                                log.debug(
                                        Thread.currentThread().getName()
                                                + ": Creating monitor for datasource id {}, environment id {}",
                                        datasourceContextIdentifier.getDatasourceId(),
                                        datasourceContextIdentifier.getEnvironmentId());
                                datasourceContextSynchronizationMonitorMap.computeIfAbsent(
                                        datasourceContextIdentifier, k -> new Object());
                            }
                        }

                        monitor = datasourceContextSynchronizationMonitorMap.get(datasourceContextIdentifier);
                    }

                    return getCachedDatasourceContextMono(
                            datasourceStorage, plugin, pluginExecutor, monitor, datasourceContextIdentifier);
                })
                .flatMap(obj -> obj)
                .subscribeOn(Schedulers.boundedElastic());
    }

    public boolean getIsStale(
            DatasourceStorage datasourceStorage, DatasourceContextIdentifier datasourceContextIdentifier) {
        DatasourceContext<?> datasourceContext = datasourceContextMap.get(datasourceContextIdentifier);
        return datasourceStorage.getDatasourceId() != null
                && datasourceContext != null
                && isUpdatedAfterCreation(datasourceStorage, datasourceContext);
    }

    /**
     * Compares the settings of the request with the settings the context was created from. The creation time cannot tell:
     * a caller may read the settings before a save and create the context after it. It is used only for settings that had
     * no update time, and compared exactly, because the settings can be updated in the millisecond of the creation.
     */
    private boolean isUpdatedAfterCreation(DatasourceStorage datasourceStorage, DatasourceContext<?> context) {
        if (context.getDatasourceUpdatedAt() != null) {
            return isAfterInMillis(datasourceStorage.getUpdatedAt(), context.getDatasourceUpdatedAt());
        }
        return datasourceStorage.getUpdatedAt() != null
                && datasourceStorage.getUpdatedAt().isAfter(context.getCreationTime());
    }

    /**
     * Mongo keeps milliseconds, so a value from memory and the same value from the database differ below that.
     *
     * @return false when either value is missing
     */
    private boolean isAfterInMillis(Instant value, Instant reference) {
        return value != null
                && reference != null
                && value.truncatedTo(ChronoUnit.MILLIS).isAfter(reference.truncatedTo(ChronoUnit.MILLIS));
    }

    /**
     * This function checks if the cached datasource context mono is in error state
     *
     * @param datasourceContextIdentifier
     * @return boolean
     */
    private boolean getIsInErrorState(DatasourceContextIdentifier datasourceContextIdentifier) {
        return datasourceContextMonoMap.get(datasourceContextIdentifier) != null
                && datasourceContextMonoMap
                        .get(datasourceContextIdentifier)
                        .toFuture()
                        .isCompletedExceptionally();
    }

    public boolean isValidDatasourceContextAvailable(
            DatasourceStorage datasourceStorage, DatasourceContextIdentifier datasourceContextIdentifier) {
        boolean isStale = getIsStale(datasourceStorage, datasourceContextIdentifier);
        boolean isInErrorState = getIsInErrorState(datasourceContextIdentifier);
        return datasourceContextMap.get(datasourceContextIdentifier) != null
                // The following condition happens when there's a timeout in the middle of destroying a connection and
                // the reactive flow interrupts, resulting in the destroy operation not completing.
                && datasourceContextMap.get(datasourceContextIdentifier).getConnection() != null
                && !isStale
                && !isInErrorState;
    }

    /**
     * This method is deprecated and should not be used. Use the method {@link #getDatasourceContext(DatasourceStorage, Plugin)}  instead.
     * such entities as possible candidates for domain mapping.
     */
    @Deprecated
    @Override
    public Mono<DatasourceContext<?>> getDatasourceContext(DatasourceStorage datasourceStorage) {
        final String datasourceId = datasourceStorage.getDatasourceId();
        DatasourceContextIdentifier datasourceContextIdentifier =
                this.initializeDatasourceContextIdentifier(datasourceStorage);
        if (datasourceId == null) {
            log.debug(
                    "This is a dry run or an embedded datasourceStorage. The datasourceStorage context would not exist in this "
                            + "scenario");
        } else {
            if (isValidDatasourceContextAvailable(datasourceStorage, datasourceContextIdentifier)) {
                log.debug("Resource context exists. Returning the same.");
                // Accessing the LRU cache to update the last accessed time
                datasourcePluginContextMapLRUCache.getIfPresent(datasourceContextIdentifier);
                return Mono.just(datasourceContextMap.get(datasourceContextIdentifier));
            }
        }

        // As per https://github.com/appsmithorg/appsmith/issues/27745, Rate Limiting needs to applied
        // on connection failure, otherwise brute force attacks may happen and our IP may get blocked
        // For connection creation, the assumption is that whenever connection creation fails error
        // is thrown by respective plugin, following plugins throw error: Postgres, Oracle, Mssql and Redshift
        // For other plugins like MySQL, SMTP, Elastic Search, ArangoDB, Redis, In createNewDatasourceContext,
        // Instead of connection, connection pool is created, connection is created when we query execution happens
        // Hence cannot add rate limiting for these plugins here. Rate limiting for plugins which create connection pool
        // should be handled separately, refer https://github.com/appsmithorg/appsmith/issues/28259

        // Note: Plugins that throw error may be using connection pool mechanism but in such cases, connection is
        // created
        // right away, where as for other plugins with connection pool, connection is created at a later time, when
        // query execution happens
        return datasourceService
                .isEndpointBlockedForConnectionRequest(datasourceStorage)
                .flatMap(isBlocked -> {
                    if (isBlocked) {
                        log.debug("Datasource is blocked for connection request");
                        return Mono.error(TOO_MANY_REQUESTS_EXCEPTION);
                    } else {
                        return createNewDatasourceContext(datasourceStorage, datasourceContextIdentifier);
                    }
                });
    }

    @Override
    public <T> Mono<T> retryOnce(DatasourceStorage datasourceStorage, Function<DatasourceContext<?>, Mono<T>> task) {
        final Mono<T> taskRunnerMono = Mono.justOrEmpty(datasourceStorage)
                .flatMap(ds -> {
                    return pluginService
                            .findById(datasourceStorage.getPluginId())
                            .flatMap(plugin -> getDatasourceContext(datasourceStorage, plugin));
                })
                // Now that we have the context (connection details), call the task.
                .flatMap(task);

        return taskRunnerMono.onErrorResume(StaleConnectionException.class, error -> {
            log.info("Looks like the connection is stale. Retrying with a fresh context.");
            return deleteDatasourceContext(datasourceStorage).then(taskRunnerMono);
        });
    }

    /**
     * removes the datasource context entry from the contextMaps. may return an empty mono
     * @param datasourceStorage
     * @return removed datasourceContext
     */
    @Override
    public Mono<DatasourceContext<?>> deleteDatasourceContext(DatasourceStorage datasourceStorage) {

        DatasourceContextIdentifier datasourceContextIdentifier =
                initializeDatasourceContextIdentifier(datasourceStorage);
        if (!datasourceContextIdentifier.isKeyValid()) {
            return Mono.empty();
        }

        DatasourceContext<?> datasourceContext = datasourceContextMap.get(datasourceContextIdentifier);
        if (datasourceContext == null) {
            // No resource context exists for this resource. Return void.
            return Mono.empty();
        }
        Mono<DatasourceContext<Object>> cachedContextMono = datasourceContextMonoMap.get(datasourceContextIdentifier);
        return pluginExecutorHelper
                .getPluginExecutor(pluginService.findById(datasourceStorage.getPluginId()))
                // datasourceDestroy blocks for pooled plugins (it closes the pool). Keep that off the I/O thread that
                // delivered the executor.
                .publishOn(Schedulers.boundedElastic())
                .flatMap(pluginExecutor -> {
                    log.info(
                            "Clearing datasource context for datasource id {}, environment id {}.",
                            datasourceContextIdentifier.getDatasourceId(),
                            datasourceContextIdentifier.getEnvironmentId());
                    pluginExecutor.datasourceDestroy(datasourceContext.getConnection());
                    if (cachedContextMono != null) {
                        datasourceContextMonoMap.remove(datasourceContextIdentifier, cachedContextMono);
                    }
                    // Drop only the entry that was destroyed. A context rebuilt while the executor was being resolved
                    // is live and stays cached, together with any LRU entry it registered.
                    if (!datasourceContextMap.remove(datasourceContextIdentifier, datasourceContext)) {
                        log.info(
                                "Datasource context for datasource id {}, environment id {} was replaced while being cleared; keeping the new one",
                                datasourceContextIdentifier.getDatasourceId(),
                                datasourceContextIdentifier.getEnvironmentId());
                        return Mono.empty();
                    }
                    // The LRU removal listener destroys whatever connection it finds in datasourceContextMap, so it
                    // runs after that entry is gone and does not close the connection a second time.
                    log.info(
                            "Invalidating the LRU cache entry for datasource id {}, environment id {} as delete datasource context is invoked",
                            datasourceContextIdentifier.getDatasourceId(),
                            datasourceContextIdentifier.getEnvironmentId());
                    datasourcePluginContextMapLRUCache.invalidate(datasourceContextIdentifier);

                    return Mono.<DatasourceContext<?>>just(datasourceContext);
                });
    }

    @Override
    public Mono<DatasourceContext<?>> invalidateDatasourceContext(DatasourceStorage datasourceStorage) {
        return invalidateDatasourceContext(datasourceStorage, null);
    }

    @Override
    public Mono<DatasourceContext<?>> invalidateDatasourceContextAfterSave(DatasourceStorage savedDatasourceStorage) {
        return invalidateDatasourceContext(savedDatasourceStorage, savedDatasourceStorage.getUpdatedAt());
    }

    private Mono<DatasourceContext<?>> invalidateDatasourceContext(
            DatasourceStorage datasourceStorage, Instant savedAt) {
        return Mono.fromCallable(() -> discardContexts(datasourceStorage, savedAt))
                // The monitor can be held while a stale connection is being closed.
                .subscribeOn(Schedulers.boundedElastic())
                .flatMap(deletedContextMono -> deletedContextMono);
    }

    /**
     * Discards the pending context and chooses the registered context to close, both under the monitor. A context that is
     * registered after that comes from a creation that started after the invalidation, and stays open.
     *
     * @param savedAt the time of the save that caused the invalidation, or null to discard every context
     * @return closes the chosen context on subscription. Empty when the current context already uses the saved settings.
     */
    private Mono<DatasourceContext<?>> discardContexts(DatasourceStorage datasourceStorage, Instant savedAt) {
        final DatasourceContextIdentifier datasourceContextIdentifier =
                initializeDatasourceContextIdentifier(datasourceStorage);
        final Object monitor = datasourceContextSynchronizationMonitorMap.get(datasourceContextIdentifier);
        if (monitor == null) {
            // No creation has started for this key, so there is no connection to close.
            return Mono.empty();
        }
        synchronized (monitor) {
            final PendingDatasourceContext pendingContext =
                    pendingDatasourceContextMap.get(datasourceContextIdentifier);
            if (isCreatedFrom(savedAt, datasourceContextMap.get(datasourceContextIdentifier))
                    || (pendingContext != null && isCreatedFrom(savedAt, pendingContext.context))) {
                log.debug(
                        "Keeping the connection for datasource id {}, environment id {}. It uses the saved settings.",
                        datasourceContextIdentifier.getDatasourceId(),
                        datasourceContextIdentifier.getEnvironmentId());
                return Mono.empty();
            }
            settingsGenerationMap.computeIfAbsent(datasourceContextIdentifier, k -> new SettingsGeneration()).number++;
            if (pendingContext != null) {
                pendingDatasourceContextMap.remove(datasourceContextIdentifier, pendingContext);
                log.info(
                        "Discarding the pending connection for datasource id {}, environment id {}.",
                        datasourceContextIdentifier.getDatasourceId(),
                        datasourceContextIdentifier.getEnvironmentId());
            }
            // Reads the context maps now, not on subscription.
            return deleteDatasourceContext(datasourceStorage);
        }
    }

    /**
     * Only the exact save time counts. The clocks of two servers can differ, so a later time does not prove that the
     * context has the newer settings.
     */
    private boolean isCreatedFrom(Instant savedAt, DatasourceContext<?> context) {
        return savedAt != null
                && context != null
                && context.getDatasourceUpdatedAt() != null
                && context.getDatasourceUpdatedAt().toEpochMilli() == savedAt.toEpochMilli();
    }

    /**
     * Provides datasource context for execution
     *
     * @param datasourceStorage
     * @param plugin
     * @return datasourceContextMono
     */
    @Override
    public Mono<DatasourceContext<?>> getDatasourceContext(DatasourceStorage datasourceStorage, Plugin plugin) {
        if (plugin.getIsRemotePlugin()) {
            return this.getRemoteDatasourceContext(plugin, datasourceStorage);
        }
        return this.getDatasourceContext(datasourceStorage);
    }

    // We can afford to make this call all the time since we already have all the info we need in context
    @Override
    public Mono<DatasourceContext<?>> getRemoteDatasourceContext(Plugin plugin, DatasourceStorage datasourceStorage) {
        final DatasourceContext<ExecutePluginDTO> datasourceContext = new DatasourceContext<>();

        return configService.getInstanceId().map(instanceId -> {
            ExecutePluginDTO executePluginDTO = new ExecutePluginDTO();
            executePluginDTO.setInstallationKey(instanceId);
            executePluginDTO.setPluginName(plugin.getPluginName());
            executePluginDTO.setPluginVersion(plugin.getVersion());
            executePluginDTO.setDatasource(new RemoteDatasourceDTO(
                    datasourceStorage.getDatasourceId(), datasourceStorage.getDatasourceConfiguration()));
            datasourceContext.setConnection(executePluginDTO);

            return datasourceContext;
        });
    }

    /**
     * Generates the custom key that is used in:
     * datasourceContextMap
     * datasourceContextMonoMap
     * datasourceContextSynchronizationMonitorMap
     *
     * @param datasourceStorage
     * @return an DatasourceContextIdentifier object
     */
    @Override
    public DatasourceContextIdentifier initializeDatasourceContextIdentifier(DatasourceStorage datasourceStorage) {
        return new DatasourceContextIdentifier(datasourceStorage.getDatasourceId(), FieldName.UNUSED_ENVIRONMENT_ID);
    }

    /**
     * A datasource context whose connection is still being created.
     */
    private static class PendingDatasourceContext {
        private final DatasourceContext<Object> context;
        private final long generationNumber;
        private final long startedAtMillis = currentTimeMillis();
        private Mono<DatasourceContext<Object>> contextMono;

        private PendingDatasourceContext(DatasourceContext<Object> context, long generationNumber) {
            this.context = context;
            this.generationNumber = generationNumber;
        }

        private boolean isShareTimeOver() {
            return currentTimeMillis() - startedAtMillis >= MAX_PENDING_CREATION_SHARE_TIME.toMillis();
        }

        private static long currentTimeMillis() {
            return Schedulers.parallel().now(TimeUnit.MILLISECONDS);
        }
    }

    /**
     * Counts the changes of the settings of a datasource that this server knows about. A slow creation may no longer be
     * in the pending map when the datasource is saved or deleted, but its generation still tells that it is outdated.
     */
    private static class SettingsGeneration {
        private long number;
        private Instant datasourceUpdatedAt = Instant.EPOCH;
    }
}
