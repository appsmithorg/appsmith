package com.external.utils;

import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.exceptions.pluginExceptions.StaleConnectionException;
import com.appsmith.external.models.DBAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.Endpoint;
import com.external.plugins.exceptions.RedshiftErrorMessages;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.pool.HikariPool;
import org.apache.commons.lang3.ObjectUtils;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.text.MessageFormat;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.appsmith.external.exceptions.pluginExceptions.BasePluginErrorMessages.CONNECTION_POOL_CLOSED_ERROR_MSG;
import static com.appsmith.external.exceptions.pluginExceptions.BasePluginErrorMessages.CONNECTION_POOL_NOT_RUNNING_ERROR_MSG;
import static com.appsmith.external.exceptions.pluginExceptions.BasePluginErrorMessages.CONNECTION_POOL_NULL_ERROR_MSG;
import static com.appsmith.external.exceptions.pluginExceptions.BasePluginErrorMessages.UNKNOWN_CONNECTION_ERROR_MSG;
import static com.external.plugins.RedshiftPlugin.JDBC_DRIVER;
import static com.external.plugins.RedshiftPlugin.REDSHIFT_DEFAULT_PORT;

public class RedshiftDatasourceUtils {

    private static final int MINIMUM_POOL_SIZE = 1;
    private static final int MAXIMUM_POOL_SIZE = 5;
    private static final long LEAK_DETECTION_TIME_MS = 60 * 1000;
    private static final String JDBC_PROTOCOL = "jdbc:redshift://";

    // Keep this rule the same as the host `validationRegex` in form.json.
    private static final Pattern HOST = Pattern.compile("[a-zA-Z0-9._-]+");

    public static final String INVALID_HOST_MESSAGE =
            "Invalid Redshift hostname. Use only letters, digits, dots, hyphens and underscores."
                    + " Do not include a protocol, port or path.";

    public static final String UNSUPPORTED_SETTINGS_MESSAGE =
            "Custom JDBC URLs and driver properties are unsupported. Create the datasource again without them.";

    public static Set<String> validateConnectionSettings(DatasourceConfiguration config) {
        Set<String> errors = new LinkedHashSet<>();
        if (CollectionUtils.isEmpty(config.getEndpoints())) {
            errors.add("Missing endpoint.");
        } else {
            for (Endpoint endpoint : config.getEndpoints()) {
                if (endpoint == null || !StringUtils.hasText(endpoint.getHost())) {
                    errors.add("Missing hostname.");
                    continue;
                }
                if (!HOST.matcher(endpoint.getHost()).matches()) {
                    errors.add(INVALID_HOST_MESSAGE);
                }
                Long port = endpoint.getPort();
                if (port != null && (port < 1 || port > 65535)) {
                    errors.add("Port must be between 1 and 65535.");
                }
            }
        }

        if (config.getConnection() == null || config.getConnection().getMode() == null) {
            errors.add("Missing connection mode.");
        }
        if (!(config.getAuthentication() instanceof DBAuth auth)) {
            errors.add("Missing authentication details.");
        } else {
            if (!StringUtils.hasLength(auth.getUsername())) {
                errors.add("Missing username for authentication.");
            }
            if (!StringUtils.hasLength(auth.getPassword())) {
                errors.add("Missing password for authentication.");
            }
            if (!StringUtils.hasText(auth.getDatabaseName())) {
                errors.add("Missing database name.");
            } else if (auth.getDatabaseName().chars().anyMatch(Character::isISOControl)) {
                errors.add("Invalid Redshift database name.");
            }
        }
        boolean hasDriverProperties = config.getProperties() != null
                && config.getProperties().stream()
                        .anyMatch(property -> property != null && StringUtils.hasText(property.getKey()));
        if (StringUtils.hasText(config.getUrl()) || hasDriverProperties) {
            errors.add(UNSUPPORTED_SETTINGS_MESSAGE);
        }
        return errors;
    }

    public static HikariDataSource createConnectionPool(
            DatasourceConfiguration datasourceConfiguration, Integer socketTimeoutSeconds)
            throws AppsmithPluginException {
        Set<String> errors = validateConnectionSettings(datasourceConfiguration);
        if (!errors.isEmpty()) {
            throw new AppsmithPluginException(
                    AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR, String.join(" ", errors));
        }
        HikariConfig config = new HikariConfig();

        config.setDriverClassName(JDBC_DRIVER);
        config.setMinimumIdle(MINIMUM_POOL_SIZE);
        config.setMaximumPoolSize(MAXIMUM_POOL_SIZE);

        // Set authentication properties
        DBAuth authentication = (DBAuth) datasourceConfiguration.getAuthentication();
        config.setUsername(authentication.getUsername());
        config.setPassword(authentication.getPassword());

        String hosts = datasourceConfiguration.getEndpoints().stream()
                .map(endpoint ->
                        endpoint.getHost() + ":" + ObjectUtils.defaultIfNull(endpoint.getPort(), REDSHIFT_DEFAULT_PORT))
                .collect(Collectors.joining(","));
        // The driver splits the URL into fields before form-decoding the database name.
        String database = URLEncoder.encode(authentication.getDatabaseName(), StandardCharsets.UTF_8);
        config.setJdbcUrl(JDBC_PROTOCOL + hosts + "/" + database);

        // Configuring leak detection threshold for 60 seconds. Any connection which hasn't been released in 60 seconds
        // should get tracked (may be falsely for long running queries) as leaked connection
        config.setLeakDetectionThreshold(LEAK_DETECTION_TIME_MS);
        config.setConnectionTimeout(60 * 1000);

        // Send a TCP keepalive probe on idle connections every 150s. Prevents half-open
        // sockets caused by NAT idle-eviction (AWS NAT Gateway default is 350s).
        config.setKeepaliveTime(150_000);

        // Bound any single socket read so a half-open connection cannot wedge the pool's
        // single-threaded connection-adder. Redshift JDBC inherits socketTimeout in seconds from pgjdbc.
        config.addDataSourceProperty("socketTimeout", String.valueOf(socketTimeoutSeconds));

        // Set read only mode if applicable
        com.appsmith.external.models.Connection configurationConnection = datasourceConfiguration.getConnection();
        switch (configurationConnection.getMode()) {
            case READ_WRITE: {
                config.setReadOnly(false);
                break;
            }
            case READ_ONLY: {
                config.setReadOnly(true);
                config.addDataSourceProperty("readOnlyMode", "always");
                break;
            }
        }

        // Now create the connection pool from the configuration
        HikariDataSource datasource = null;
        try {
            datasource = new HikariDataSource(config);
        } catch (HikariPool.PoolInitializationException e) {
            throw new AppsmithPluginException(
                    AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR,
                    RedshiftErrorMessages.CONNECTION_POOL_CREATION_FAILED_ERROR_MSG,
                    e.getMessage());
        }

        return datasource;
    }

    public void checkHikariCPConnectionPoolValidity(HikariDataSource connectionPool, String pluginName)
            throws StaleConnectionException {
        if (connectionPool == null || connectionPool.isClosed() || !connectionPool.isRunning()) {
            String printMessage = MessageFormat.format(
                    Thread.currentThread().getName()
                            + ": Encountered stale connection pool in {0} plugin. Reporting back.",
                    pluginName);
            System.out.println(printMessage);

            if (connectionPool == null) {
                throw new StaleConnectionException(CONNECTION_POOL_NULL_ERROR_MSG);
            } else if (connectionPool.isClosed()) {
                throw new StaleConnectionException(CONNECTION_POOL_CLOSED_ERROR_MSG);
            } else if (!connectionPool.isRunning()) {
                throw new StaleConnectionException(CONNECTION_POOL_NOT_RUNNING_ERROR_MSG);
            } else {
                /**
                 * Ideally, code flow is never expected to reach here. However, this section has been added to catch
                 * those cases wherein a developer updates the parent if condition but does not update the nested
                 * if else conditions.
                 */
                throw new StaleConnectionException(UNKNOWN_CONNECTION_ERROR_MSG);
            }
        }
    }

    public Connection getConnectionFromHikariConnectionPool(HikariDataSource connectionPool, String pluginName)
            throws SQLException {
        checkHikariCPConnectionPoolValidity(connectionPool, pluginName);
        return connectionPool.getConnection();
    }
}
