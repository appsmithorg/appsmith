package com.appsmith.external.helpers;

import com.appsmith.external.constants.DataType;
import com.appsmith.external.datatypes.ClientDataType;
import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.ActionExecutionRequest;
import com.appsmith.external.models.MustacheBindingToken;
import com.appsmith.external.models.Param;
import com.appsmith.external.models.Property;
import com.appsmith.external.models.PsParameterDTO;
import com.appsmith.external.models.RequestParamDTO;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Time;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.appsmith.external.constants.ActionConstants.ACTION_CONFIGURATION_BODY;
import static com.appsmith.external.helpers.PluginUtils.getPSParamLabel;

/** An execution-local SQL template. Preparing a query must leave the saved action intact for retries. */
public final class JdbcQuery {
    private final String sql;
    private final String displaySql;
    private final List<Parameter> parameters;

    private JdbcQuery(String sql, String displaySql, List<Parameter> parameters) {
        this.sql = sql;
        this.displaySql = displaySql;
        this.parameters = parameters;
    }

    public static boolean isPreparedStatementDisabled(ActionConfiguration action) {
        List<Property> settings = action.getPluginSpecifiedTemplates();
        if (settings == null || settings.isEmpty() || settings.get(0) == null) {
            return false;
        }
        Object value = settings.get(0).getValue();
        return Boolean.FALSE.equals(value) || (value instanceof String text && "false".equalsIgnoreCase(text.trim()));
    }

    public static JdbcQuery plain(String sql) {
        return new JdbcQuery(sql, sql, List.of());
    }

    public static JdbcQuery prepare(String template, ExecuteActionDTO execution) {
        Map<String, Param> values = new HashMap<>();
        if (execution != null && execution.getParams() != null) {
            for (Param param : execution.getParams()) {
                if (param != null && param.getKey() != null) {
                    values.putIfAbsent(param.getKey().trim(), param);
                }
            }
        }

        StringBuilder sql = new StringBuilder();
        StringBuilder display = new StringBuilder();
        List<Parameter> parameters = new ArrayList<>();
        int cursor = 0;
        for (MustacheBindingToken token : MustacheHelper.tokenize(template)) {
            if (!token.getIncludesHandleBars()) {
                continue;
            }
            String expression = token.getValue();
            String key = expression.substring(2, expression.length() - 2).trim();
            Param param = values.get(key);
            if (param == null) {
                throw new AppsmithPluginException(AppsmithPluginError.SMART_SUBSTITUTION_VALUE_MISSING, key);
            }
            parameters.add(Parameter.from(param));

            // Strip quotes around a whole value only. Leave unrelated SQL literals such as '?' untouched.
            int start = token.getStartIndex();
            int end = start + expression.length();
            if (start > cursor
                    && end < template.length()
                    && template.charAt(start - 1) == '\''
                    && template.charAt(end) == '\'') {
                start--;
                end++;
            }
            sql.append(template, cursor, start).append('?');
            display.append(template, cursor, start).append(getPSParamLabel(parameters.size()));
            cursor = end;
        }

        if (parameters.isEmpty()) {
            return plain(template);
        }
        return new JdbcQuery(
                sql.append(template, cursor, template.length()).toString(),
                display.append(template, cursor, template.length()).toString(),
                parameters);
    }

    public String sql() {
        return sql;
    }

    /** The caller owns the statement, including when a parameter setter fails. */
    public Statement createStatement(Connection connection) throws SQLException {
        return parameters.isEmpty() ? connection.createStatement() : connection.prepareStatement(sql);
    }

    public boolean execute(Statement statement) throws SQLException {
        if (parameters.isEmpty()) {
            return statement.execute(sql);
        }
        return bind(statement).execute();
    }

    public ResultSet executeQuery(Statement statement) throws SQLException {
        return parameters.isEmpty()
                ? statement.executeQuery(sql)
                : bind(statement).executeQuery();
    }

    private PreparedStatement bind(Statement statement) throws SQLException {
        PreparedStatement prepared = (PreparedStatement) statement;
        for (int i = 0; i < parameters.size(); i++) {
            parameters.get(i).bind(prepared, i + 1);
        }
        return prepared;
    }

    public ActionExecutionRequest request() {
        ActionExecutionRequest request = new ActionExecutionRequest();
        request.setQuery(sql);
        request.setProperties(Map.of("preparedStatement", !parameters.isEmpty()));
        Map<String, Object> labels = new LinkedHashMap<>();
        for (Parameter parameter : parameters) {
            labels.put(
                    getPSParamLabel(labels.size() + 1),
                    new PsParameterDTO(parameter.value(), parameter.type().name()));
        }
        request.setRequestParams(List.of(new RequestParamDTO(
                ACTION_CONFIGURATION_BODY, displaySql, null, null, labels.isEmpty() ? null : labels)));
        return request;
    }

    private record Parameter(DataType type, String value) {
        static Parameter from(Param param) {
            String value = param.getValue();
            if (param.getClientDataType() == ClientDataType.ARRAY) {
                throw new AppsmithPluginException(
                        AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                        "Use one scalar value per SQL parameter. Array bindings are not supported.");
            }
            DataType type = value == null
                    ? DataType.NULL
                    : DataTypeServiceUtils.getAppsmithType(param.getClientDataType(), value)
                            .type();
            // JDBC Time would silently truncate fractional seconds or discard an offset.
            if (type == DataType.TIME && !value.matches("[0-9]{2}:[0-9]{2}(:[0-9]{2})?")) {
                type = DataType.STRING;
            }
            return new Parameter(type, value);
        }

        void bind(PreparedStatement statement, int index) throws SQLException {
            switch (type) {
                case NULL -> statement.setNull(index, Types.NULL);
                case INTEGER -> statement.setInt(index, Integer.parseInt(value));
                case LONG -> statement.setLong(index, Long.parseLong(value));
                case FLOAT, DOUBLE, BIGDECIMAL -> statement.setBigDecimal(index, new BigDecimal(value));
                case BOOLEAN -> statement.setBoolean(index, Boolean.parseBoolean(value));
                case DATE -> statement.setDate(index, Date.valueOf(value));
                case TIME -> statement.setTime(index, Time.valueOf(LocalTime.parse(value)));
                case TIMESTAMP -> statement.setTimestamp(index, Timestamp.valueOf(value));
                case STRING, JSON_OBJECT -> statement.setString(index, value);
                default ->
                    throw new AppsmithPluginException(
                            AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                            "Unsupported SQL parameter type " + type);
            }
        }
    }
}
