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
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.appsmith.external.constants.ActionConstants.ACTION_CONFIGURATION_BODY;
import static com.appsmith.external.helpers.PluginUtils.getPSParamLabel;

/** An execution-local SQL template. Preparing a query must leave the saved action intact for retries. */
public final class JdbcQuery {
    public enum Dialect {
        STANDARD,
        DATABRICKS
    }

    // Only these literal prefixes may become SQL cast targets. Match against the saved template.
    private static final Pattern DATABRICKS_LITERAL =
            Pattern.compile("(?i)(?:(DATE|TIMESTAMP(?:_NTZ|_LTZ)?)\\b\\s*)?(R)?['\"]");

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
        return prepare(template, execution, Dialect.STANDARD);
    }

    public static JdbcQuery prepare(String template, ExecuteActionDTO execution, Dialect dialect) {
        Map<String, Param> values = new HashMap<>();
        if (execution != null && execution.getParams() != null) {
            for (Param param : execution.getParams()) {
                if (param != null && param.getKey() != null) {
                    values.putIfAbsent(param.getKey().trim(), param);
                }
            }
        }

        // Work with source offsets. Quotes inside a binding expression belong to JavaScript, not SQL.
        Map<Integer, MustacheBindingToken> bindings = new HashMap<>();
        for (MustacheBindingToken token : MustacheHelper.tokenize(template)) {
            if (token.getIncludesHandleBars()) {
                bindings.put(token.getStartIndex(), token);
            }
        }
        if (bindings.isEmpty()) {
            return plain(template);
        }

        StringBuilder sql = new StringBuilder();
        StringBuilder display = new StringBuilder();
        List<Parameter> parameters = new ArrayList<>();
        Matcher databricks = dialect == Dialect.DATABRICKS ? DATABRICKS_LITERAL.matcher(template) : null;
        int cursor = 0;
        int pos = 0;
        while (pos < template.length()) {
            int start = pos;
            String castType = null;
            MustacheBindingToken binding = bindings.get(pos);
            if (binding != null) {
                parameters.add(parameterFor(binding, values));
                pos += binding.getValue().length();
            } else {
                boolean raw = false;
                if (databricks != null
                        && (pos == 0 || !Character.isJavaIdentifierPart(template.charAt(pos - 1)))
                        && databricks.region(pos, template.length()).lookingAt()) {
                    castType = databricks.group(1);
                    raw = databricks.group(2) != null;
                    pos = databricks.end() - 1;
                } else if (template.charAt(pos) != '\'' && !(databricks != null && template.charAt(pos) == '"')) {
                    pos = skipSqlToken(template, pos, dialect);
                    continue;
                }
                StringLiteral literal = readStringLiteral(template, pos, dialect, raw, bindings, values);
                pos = literal.end();
                if (literal.parameter() == null) {
                    continue;
                }
                parameters.add(literal.parameter());
            }
            sql.append(template, cursor, start);
            display.append(template, cursor, start);
            String label = getPSParamLabel(parameters.size());
            if (castType == null) {
                sql.append('?');
                display.append(label);
            } else {
                String suffix = " AS " + castType.toUpperCase(Locale.ROOT) + ")";
                sql.append("CAST(?").append(suffix);
                display.append("CAST(").append(label).append(suffix);
            }
            cursor = pos;
        }
        return new JdbcQuery(
                sql.append(template, cursor, template.length()).toString(),
                display.append(template, cursor, template.length()).toString(),
                parameters);
    }

    private static Parameter parameterFor(MustacheBindingToken binding, Map<String, Param> values) {
        String expression = binding.getValue();
        String key = expression.substring(2, expression.length() - 2).trim();
        Param param = values.get(key);
        if (param == null) {
            throw new AppsmithPluginException(AppsmithPluginError.SMART_SUBSTITUTION_VALUE_MISSING, key);
        }
        return Parameter.from(param);
    }

    // JDBC cannot see a marker inside a string. Bind the entire literal, including any LIKE wildcards,
    // as a single value. Only an ordinary, non-raw literal can retain the binding's inferred type.
    private static StringLiteral readStringLiteral(
            String template,
            int start,
            Dialect dialect,
            boolean raw,
            Map<Integer, MustacheBindingToken> bindings,
            Map<String, Param> values) {
        char quote = template.charAt(start);
        int pos = start + 1;
        int segment = pos;
        StringBuilder text = new StringBuilder();
        boolean hasBinding = false;
        Parameter soleValue = null;
        boolean hasBackslash = false;
        boolean hasNull = false;
        while (pos < template.length()) {
            MustacheBindingToken binding = bindings.get(pos);
            if (binding != null) {
                Parameter parameter = parameterFor(binding, values);
                hasBinding = true;
                soleValue = !raw && pos == start + 1 ? parameter : null;
                hasNull |= parameter.type() == DataType.NULL;
                text.append(template, segment, pos).append(parameter.value());
                pos += binding.getValue().length();
                segment = pos;
            } else if (template.charAt(pos) == quote) {
                if (dialect == Dialect.STANDARD && template.startsWith("''", pos)) {
                    text.append(template, segment, pos).append(quote);
                    pos += 2;
                    segment = pos;
                    soleValue = null;
                    continue;
                }
                // Databricks joins neighboring literals before evaluation, even across whitespace.
                int next = dialect == Dialect.DATABRICKS ? nextDatabricksString(template, pos + 1) : -1;
                if (next >= 0) {
                    text.append(template, segment, pos);
                    raw = template.charAt(next) == 'r' || template.charAt(next) == 'R';
                    int opening = raw ? next + 1 : next;
                    quote = template.charAt(opening);
                    pos = opening + 1;
                    segment = pos;
                    soleValue = null;
                    continue;
                }
                if (!hasBinding) {
                    return new StringLiteral(pos + 1, null);
                }
                if (soleValue != null && pos == segment) {
                    return new StringLiteral(pos + 1, soleValue);
                }
                // Backslash escapes vary across warehouses. Do not guess how the driver decodes them.
                if (hasBackslash) {
                    throw new AppsmithPluginException(
                            AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                            "Move backslash escapes into the binding or use SQL concatenation.");
                }
                text.append(template, segment, pos);
                Parameter value =
                        hasNull ? new Parameter(DataType.NULL, null) : new Parameter(DataType.STRING, text.toString());
                return new StringLiteral(pos + 1, value);
            } else if (!raw && template.charAt(pos) == '\\') {
                hasBackslash = true;
                pos += bindings.containsKey(pos + 1) ? 1 : 2;
            } else {
                pos++;
            }
        }
        throw new AppsmithPluginException(
                AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                "Close the SQL string literal before running the query.");
    }

    private record StringLiteral(int end, Parameter parameter) {}

    private static int nextDatabricksString(String template, int pos) {
        while (pos < template.length()) {
            char ch = template.charAt(pos);
            if (Character.isWhitespace(ch)) {
                pos++;
            } else if (template.startsWith("--", pos) || template.startsWith("/*", pos)) {
                pos = skipSqlToken(template, pos, Dialect.DATABRICKS);
            } else {
                int opening = ch == 'r' || ch == 'R' ? pos + 1 : pos;
                return template.startsWith("'", opening) || template.startsWith("\"", opening) ? pos : -1;
            }
        }
        return -1;
    }

    // Apostrophes in comments, delimited identifiers and dollar-quoted text do not start SQL strings.
    private static int skipSqlToken(String template, int pos, Dialect dialect) {
        if (template.startsWith("--", pos)) {
            int end = pos + 2;
            while (end < template.length() && template.charAt(end) != '\n' && template.charAt(end) != '\r') {
                end++;
            }
            return end;
        }
        if (template.startsWith("/*", pos)) {
            int depth = 1;
            int end = pos + 2;
            while (end < template.length() && depth > 0) {
                if (template.startsWith("*/", end)) {
                    depth--;
                    end += 2;
                } else if (dialect == Dialect.DATABRICKS && template.startsWith("/*", end)) {
                    depth++;
                    end += 2;
                } else {
                    end++;
                }
            }
            return end;
        }
        char ch = template.charAt(pos);
        String delimiter =
                switch (ch) {
                    case '"', '`' -> String.valueOf(ch);
                    case '$' -> dollarQuoteDelimiter(template, pos);
                    default -> null;
                };
        if (delimiter != null) {
            int end = template.indexOf(delimiter, pos + delimiter.length());
            int limit = end < 0 ? template.length() : end;
            if (template.indexOf("{{", pos + delimiter.length(), limit) >= 0) {
                throw new AppsmithPluginException(
                        AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                        "Use a value binding outside quoted identifiers and dollar-quoted text.");
            }
            return end < 0 ? template.length() : end + delimiter.length();
        }
        return pos + 1;
    }

    // Match the Redshift JDBC parser: a dollar quote starts outside an identifier and may have a tag.
    private static String dollarQuoteDelimiter(String template, int pos) {
        if (pos > 0 && Character.isJavaIdentifierPart(template.charAt(pos - 1))) {
            return null;
        }
        for (int i = pos + 1; i < template.length(); i++) {
            char ch = template.charAt(i);
            if (ch == '$') {
                return template.substring(pos, i + 1);
            }
            boolean valid = i == pos + 1 ? Character.isJavaIdentifierStart(ch) : Character.isJavaIdentifierPart(ch);
            if (!valid) {
                return null;
            }
        }
        return null;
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
        PreparedStatement prepared = (PreparedStatement) statement;
        for (int i = 0; i < parameters.size(); i++) {
            parameters.get(i).bind(prepared, i + 1);
        }
        return prepared.execute();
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
