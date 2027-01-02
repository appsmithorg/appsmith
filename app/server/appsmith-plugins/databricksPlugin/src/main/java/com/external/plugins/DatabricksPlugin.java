package com.external.plugins;

import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.exceptions.pluginExceptions.StaleConnectionException;
import com.appsmith.external.helpers.JdbcQuery;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.ActionExecutionResult;
import com.appsmith.external.models.BearerTokenAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.DatasourceStructure;
import com.appsmith.external.models.Endpoint;
import com.appsmith.external.models.Property;
import com.appsmith.external.plugins.BasePlugin;
import com.appsmith.external.plugins.PluginExecutor;
import com.databricks.client.hivecommon.core.CoreUtils;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.ObjectUtils;
import org.pf4j.Extension;
import org.pf4j.PluginWrapper;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.sql.Connection;
import java.sql.Driver;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static com.appsmith.external.exceptions.pluginExceptions.BasePluginErrorMessages.CONNECTION_CLOSED_ERROR_MSG;
import static com.appsmith.external.exceptions.pluginExceptions.BasePluginErrorMessages.CONNECTION_INVALID_ERROR_MSG;
import static com.appsmith.external.exceptions.pluginExceptions.BasePluginErrorMessages.CONNECTION_NULL_ERROR_MSG;
import static com.appsmith.external.helpers.PluginUtils.getColumnsListForJdbcPlugin;
import static com.external.plugins.exceptions.DatabricksErrorMessages.DS_INVALID_HOST_ERROR_MSG;
import static com.external.plugins.exceptions.DatabricksErrorMessages.DS_LOCAL_STAGING_SETTING_NOT_ALLOWED_ERROR_MSG;
import static com.external.plugins.exceptions.DatabricksErrorMessages.DS_UNREADABLE_JDBC_URL_ERROR_MSG;
import static com.external.plugins.exceptions.DatabricksErrorMessages.INVALID_JDBC_URL_ERROR_MSG;
import static com.external.plugins.exceptions.DatabricksErrorMessages.QUERY_EXECUTION_FAILED_ERROR_MSG;
import static com.external.plugins.exceptions.DatabricksPluginError.QUERY_EXECUTION_FAILED;

public class DatabricksPlugin extends BasePlugin {

    private static final String JDBC_URL_PREFIX = "jdbc:databricks://";

    private static final String JDBC_URL_SCHEME = "jdbc:databricks:";

    /**
     * Driver setting that the plugin does not allow in a connection URL.
     */
    private static final String LOCAL_STAGING_SETTING = "StagingAllowedLocalPaths";

    public static final int VALIDITY_CHECK_TIMEOUT = 5;
    private static final int INITIAL_ROWLIST_CAPACITY = 50;
    private static final int CATALOG_INDEX = 2;
    private static final int SCHEMA_INDEX = 3;
    private static final int CONFIGURATION_TYPE_INDEX = 0;
    private static final int JDBC_URL_INDEX = 5;
    private static final long DEFAULT_PORT = 443L;
    private static final int HTTP_PATH_INDEX = 1;
    private static final int USER_AGENT_TAG = 4;
    private static final String FORM_PROPERTIES_CONFIGURATION = "FORM_PROPERTIES_CONFIGURATION";
    private static final String JDBC_URL_CONFIGURATION = "JDBC_URL_CONFIGURATION";

    private static final String TABLES_QUERY =
            """
            SELECT TABLE_SCHEMA as schema_name, table_name,
            column_name, data_type, is_nullable,
            column_default
            FROM system.INFORMATION_SCHEMA.COLUMNS where table_schema <> 'information_schema'
            """;

    public DatabricksPlugin(PluginWrapper wrapper) {
        super(wrapper);
    }

    @Slf4j
    @Extension
    public static class DatabricksPluginExecutor implements PluginExecutor<Connection> {

        private final Driver jdbcDriver;

        public DatabricksPluginExecutor() {
            this(new com.databricks.client.jdbc.Driver());
        }

        DatabricksPluginExecutor(Driver jdbcDriver) {
            this.jdbcDriver = jdbcDriver;
        }

        @Override
        public Mono<ActionExecutionResult> executeParameterized(
                Connection connection,
                ExecuteActionDTO execution,
                DatasourceConfiguration datasourceConfiguration,
                ActionConfiguration actionConfiguration) {
            if (JdbcQuery.isPreparedStatementDisabled(actionConfiguration)) {
                return PluginExecutor.super.executeParameterized(
                        connection, execution, datasourceConfiguration, actionConfiguration);
            }
            return Mono.defer(() -> executeQuery(
                    connection,
                    JdbcQuery.prepare(actionConfiguration.getBody(), execution, JdbcQuery.Dialect.DATABRICKS)));
        }

        @Override
        public Mono<ActionExecutionResult> execute(
                Connection connection,
                DatasourceConfiguration datasourceConfiguration,
                ActionConfiguration actionConfiguration) {
            return executeQuery(connection, JdbcQuery.plain(actionConfiguration.getBody()));
        }

        private Mono<ActionExecutionResult> executeQuery(Connection connection, JdbcQuery jdbcQuery) {

            List<Map<String, Object>> rowsList = new ArrayList<>(INITIAL_ROWLIST_CAPACITY);
            final List<String> columnsList = new ArrayList<>();

            return (Mono<ActionExecutionResult>) Mono.fromCallable(() -> {
                        log.debug(Thread.currentThread().getName()
                                + ": creating action execution result from Databricks plugin.");
                        try {

                            // Check for connection validity :
                            if (connection == null) {
                                return Mono.error(new StaleConnectionException(CONNECTION_NULL_ERROR_MSG));
                            } else if (connection.isClosed()) {
                                return Mono.error(new StaleConnectionException(CONNECTION_CLOSED_ERROR_MSG));
                            } else if (!connection.isValid(VALIDITY_CHECK_TIMEOUT)) {
                                /**
                                 * Not adding explicit `!sqlConnectionFromPool.isValid(VALIDITY_CHECK_TIMEOUT)`
                                 * check here because this check may take few seconds to complete hence adding
                                 * extra time delay.
                                 */
                                return Mono.error(new StaleConnectionException(CONNECTION_INVALID_ERROR_MSG));
                            }

                        } catch (SQLException error) {
                            error.printStackTrace();
                            // This should not happen ideally.
                            log.error("Error checking validity of Databricks connection : " + error.getMessage());
                        }

                        ActionExecutionResult result = new ActionExecutionResult();
                        result.setIsExecutionSuccess(true);

                        result.setRequest(jdbcQuery.request());
                        try (Statement statement = jdbcQuery.createStatement(connection)) {
                            boolean hasResultSet = jdbcQuery.execute(statement);

                            if (!hasResultSet) {
                                // This must be an update/delete/insert kind of query which did not return any results.
                                // Lets set sample response and return back.
                                Map<String, Object> successResponse = Map.of("success", true);
                                result.setBody(objectMapper.valueToTree(successResponse));
                                return Mono.just(result);
                            }

                            ResultSet resultSet = statement.getResultSet();

                            ResultSetMetaData metaData = resultSet.getMetaData();
                            int colCount = metaData.getColumnCount();
                            columnsList.addAll(getColumnsListForJdbcPlugin(metaData));

                            while (resultSet.next()) {
                                // Use `LinkedHashMap` here so that the column ordering is preserved in the response.
                                Map<String, Object> row = new LinkedHashMap<>(colCount);

                                for (int i = 1; i <= colCount; i++) {
                                    Object value;

                                    Object resultSetObject = resultSet.getObject(i);
                                    if (resultSetObject == null) {
                                        value = null;
                                    } else {
                                        value = resultSetObject;
                                    }

                                    row.put(metaData.getColumnName(i), value);
                                }

                                rowsList.add(row);
                            }

                        } catch (SQLException e) {

                            String sqlState = e.getSQLState();
                            // Databricks returns true on isValid check even if the connection is stale.
                            // This scenario in particular happens when the connection was established before
                            // the cluster restarts. The sql state here corresponds to bad connection link
                            // and hence the correct action is to throw a StaleConnectionException.
                            if (sqlState != null && sqlState.equals("08S01")) {
                                return Mono.error(new StaleConnectionException(CONNECTION_CLOSED_ERROR_MSG));
                            }

                            return Mono.error(new AppsmithPluginException(
                                    QUERY_EXECUTION_FAILED,
                                    QUERY_EXECUTION_FAILED_ERROR_MSG,
                                    e.getMessage(),
                                    "SQLSTATE: " + sqlState));
                        }

                        result.setBody(objectMapper.valueToTree(rowsList));
                        return Mono.just(result);
                    })
                    .flatMap(obj -> obj)
                    .subscribeOn(Schedulers.boundedElastic());
        }

        @Override
        public Mono<Connection> datasourceCreate(DatasourceConfiguration datasourceConfiguration) {

            log.debug(Thread.currentThread().getName() + ": datasourceCreate() called for Databricks plugin.");

            BearerTokenAuth bearerTokenAuth = (BearerTokenAuth) datasourceConfiguration.getAuthentication();

            Properties p = new Properties();
            p.put("UID", "token");
            p.put("PWD", bearerTokenAuth.getBearerToken() == null ? "" : bearerTokenAuth.getBearerToken());
            String url;
            if (JDBC_URL_CONFIGURATION.equals(datasourceConfiguration
                    .getProperties()
                    .get(CONFIGURATION_TYPE_INDEX)
                    .getValue())) {
                url = (String) datasourceConfiguration
                        .getProperties()
                        .get(JDBC_URL_INDEX)
                        .getValue();
            } else if (FORM_PROPERTIES_CONFIGURATION.equals(datasourceConfiguration
                    .getProperties()
                    .get(CONFIGURATION_TYPE_INDEX)
                    .getValue())) {
                if (endpointsContainConnectionStringCharacters(datasourceConfiguration.getEndpoints())) {
                    return Mono.error(new AppsmithPluginException(
                            AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR, DS_INVALID_HOST_ERROR_MSG));
                }

                // Set up the connection URL
                StringBuilder urlBuilder = new StringBuilder("jdbc:databricks://");

                List<String> hosts = datasourceConfiguration.getEndpoints().stream()
                        .map(endpoint ->
                                endpoint.getHost() + ":" + ObjectUtils.defaultIfNull(endpoint.getPort(), DEFAULT_PORT))
                        .collect(Collectors.toList());

                urlBuilder.append(String.join(",", hosts)).append(";");

                url = urlBuilder.toString();

                p.put(
                        "httpPath",
                        datasourceConfiguration
                                .getProperties()
                                .get(HTTP_PATH_INDEX)
                                .getValue());
                p.put("AuthMech", "3");

                // Always enable SSL for Databricks connections.
                p.put("SSL", "1");

                // Add user agent tag. Default to Appsmith if not provided.
                String userAgentTag = (String) datasourceConfiguration
                        .getProperties()
                        .get(USER_AGENT_TAG)
                        .getValue();
                if (!StringUtils.hasText(userAgentTag)) {
                    userAgentTag = "Appsmith";
                }

                p.put("UserAgentEntry", userAgentTag);
            } else {
                url = "";
            }

            if (!StringUtils.hasText(url) || !url.startsWith(JDBC_URL_PREFIX)) {
                return Mono.error(new AppsmithPluginException(
                        AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR, INVALID_JDBC_URL_ERROR_MSG));
            }

            Set<String> urlSettingNames = driverSettingNames(url);
            if (urlSettingNames == null) {
                return Mono.error(new AppsmithPluginException(
                        AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR, DS_UNREADABLE_JDBC_URL_ERROR_MSG));
            }
            if (setsLocalStaging(urlSettingNames)) {
                return Mono.error(new AppsmithPluginException(
                        AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR,
                        DS_LOCAL_STAGING_SETTING_NOT_ALLOWED_ERROR_MSG));
            }

            return (Mono<Connection>) Mono.fromCallable(() -> {
                        log.debug(Thread.currentThread().getName() + ": creating connection from Databricks plugin.");
                        Connection connection = jdbcDriver.connect(url, p);
                        if (connection == null) {
                            throw new AppsmithPluginException(
                                    AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR, INVALID_JDBC_URL_ERROR_MSG);
                        }

                        // Execute statements to default catalog and schema for all queries on this datasource.
                        if (FORM_PROPERTIES_CONFIGURATION.equals(datasourceConfiguration
                                .getProperties()
                                .get(CONFIGURATION_TYPE_INDEX)
                                .getValue())) {
                            try (Statement statement = connection.createStatement(); ) {
                                String catalog = (String) datasourceConfiguration
                                        .getProperties()
                                        .get(CATALOG_INDEX)
                                        .getValue();
                                if (!StringUtils.hasText(catalog)) {
                                    catalog = "samples";
                                }
                                String useCatalogQuery = "USE CATALOG " + catalog;
                                statement.execute(useCatalogQuery);
                            } catch (SQLException e) {
                                return Mono.error(new AppsmithPluginException(
                                        AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                                        "The Appsmith server has failed to change the catalog.",
                                        e.getMessage()));
                            }

                            try (Statement statement = connection.createStatement(); ) {
                                String schema = (String) datasourceConfiguration
                                        .getProperties()
                                        .get(SCHEMA_INDEX)
                                        .getValue();
                                if (!StringUtils.hasText(schema)) {
                                    schema = "default";
                                }
                                String useSchemaQuery = "USE SCHEMA " + schema;
                                statement.execute(useSchemaQuery);
                            } catch (SQLException e) {
                                return Mono.error(new AppsmithPluginException(
                                        AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                                        "The Appsmith server has failed to change the schema",
                                        e.getMessage()));
                            }
                        }

                        return Mono.just(connection);
                    })
                    .flatMap(obj -> obj)
                    .subscribeOn(Schedulers.boundedElastic());
        }

        @Override
        public void datasourceDestroy(Connection connection) {
            log.debug(Thread.currentThread().getName() + ": datasourceDestroy() called for Databricks plugin.");
            try {
                if (connection != null) {
                    connection.close();
                }
            } catch (SQLException e) {
                // This should not happen ideally.
                log.error("Error closing Databricks connection : " + e.getMessage());
            }
        }

        @Override
        public Set<String> validateDatasource(DatasourceConfiguration datasourceConfiguration) {
            Set<String> invalids = new HashSet<>();
            Object configurationType = propertyValue(datasourceConfiguration, CONFIGURATION_TYPE_INDEX);

            if (JDBC_URL_CONFIGURATION.equals(configurationType)) {
                if (propertyValue(datasourceConfiguration, JDBC_URL_INDEX) instanceof String url
                        && url.startsWith(JDBC_URL_PREFIX)) {
                    Set<String> urlSettingNames = driverSettingNames(url);
                    if (urlSettingNames == null) {
                        invalids.add(DS_UNREADABLE_JDBC_URL_ERROR_MSG);
                    } else if (setsLocalStaging(urlSettingNames)) {
                        invalids.add(DS_LOCAL_STAGING_SETTING_NOT_ALLOWED_ERROR_MSG);
                    }
                }
            } else if (FORM_PROPERTIES_CONFIGURATION.equals(configurationType)
                    && endpointsContainConnectionStringCharacters(datasourceConfiguration.getEndpoints())) {
                invalids.add(DS_INVALID_HOST_ERROR_MSG);
            }

            return invalids;
        }

        private static Object propertyValue(DatasourceConfiguration datasourceConfiguration, int index) {
            List<Property> properties = datasourceConfiguration.getProperties();
            if (properties == null || properties.size() <= index || properties.get(index) == null) {
                return null;
            }
            return properties.get(index).getValue();
        }

        /**
         * Returns the names of the settings that the driver reads from this URL, or {@code null} when the driver
         * cannot read the URL. The method uses the driver's own URL parser, so it reads setting names, their case
         * and the whitespace around them the way the driver does.
         */
        private static Set<String> driverSettingNames(String url) {
            Properties settings = new Properties();
            if (!CoreUtils.parseSubName(url.substring(JDBC_URL_SCHEME.length()), settings)) {
                return null;
            }
            return settings.stringPropertyNames();
        }

        private static boolean setsLocalStaging(Set<String> settingNames) {
            return settingNames.stream().anyMatch(LOCAL_STAGING_SETTING::equalsIgnoreCase);
        }

        private static boolean endpointsContainConnectionStringCharacters(List<Endpoint> endpoints) {
            return endpoints != null
                    && endpoints.stream()
                            .anyMatch(endpoint ->
                                    endpoint != null && hostContainsConnectionStringCharacters(endpoint.getHost()));
        }

        /**
         * Returns true if the host contains a semicolon, an equals sign or an ISO control character. The plugin
         * refuses these characters in a host.
         */
        private static boolean hostContainsConnectionStringCharacters(String host) {
            if (!StringUtils.hasLength(host)) {
                return false;
            }
            return host.chars().anyMatch(c -> c == ';' || c == '=' || Character.isISOControl(c));
        }

        @Override
        public Mono<DatasourceStructure> getStructure(
                Connection connection, DatasourceConfiguration datasourceConfiguration) {
            log.debug(Thread.currentThread().getName() + ": getStructure() called for Databricks plugin.");
            return Mono.fromSupplier(() -> {
                        log.debug(Thread.currentThread().getName()
                                + ": fetching datasource structure from Databricks plugin.");
                        final DatasourceStructure structure = new DatasourceStructure();
                        final Map<String, DatasourceStructure.Table> tablesByName =
                                new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

                        try (Statement statement = connection.createStatement();
                                ResultSet columnsResultSet = statement.executeQuery(TABLES_QUERY)) {

                            while (columnsResultSet.next()) {
                                final String schemaName = columnsResultSet.getString("schema_name");
                                final String tableName = columnsResultSet.getString("table_name");
                                final String fullTableName = schemaName + "." + tableName;
                                if (!tablesByName.containsKey(fullTableName)) {
                                    tablesByName.put(
                                            fullTableName,
                                            new DatasourceStructure.Table(
                                                    DatasourceStructure.TableType.TABLE,
                                                    schemaName,
                                                    fullTableName,
                                                    new ArrayList<>(),
                                                    new ArrayList<>(),
                                                    new ArrayList<>()));
                                }
                                final DatasourceStructure.Table table = tablesByName.get(fullTableName);
                                final String defaultExpr = columnsResultSet.getString("column_default");

                                table.getColumns()
                                        .add(new DatasourceStructure.Column(
                                                columnsResultSet.getString("column_name"),
                                                columnsResultSet.getString("data_type"),
                                                defaultExpr,
                                                null));
                            }
                            structure.setTables(new ArrayList<>(tablesByName.values()));
                            for (DatasourceStructure.Table table : structure.getTables()) {
                                table.getKeys().sort(Comparator.naturalOrder());
                            }
                            return structure;
                        } catch (SQLException e) {
                            return Mono.error(new AppsmithPluginException(
                                    AppsmithPluginError.PLUGIN_GET_STRUCTURE_ERROR,
                                    "The Appsmith server has failed to fetch the structure of your schema.",
                                    e.getMessage(),
                                    "SQLSTATE: " + e.getSQLState()));
                        }
                    })
                    .map(resultStructure -> (DatasourceStructure) resultStructure)
                    .subscribeOn(Schedulers.boundedElastic());
        }
    }
}
