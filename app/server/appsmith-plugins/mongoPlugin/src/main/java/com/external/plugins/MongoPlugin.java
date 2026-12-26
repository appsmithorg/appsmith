package com.external.plugins;

import com.appsmith.external.constants.DataType;
import com.appsmith.external.constants.DisplayDataType;
import com.appsmith.external.datatypes.AppsmithType;
import com.appsmith.external.datatypes.ClientDataType;
import com.appsmith.external.dtos.ExecuteActionDTO;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.exceptions.pluginExceptions.StaleConnectionException;
import com.appsmith.external.helpers.DataTypeServiceUtils;
import com.appsmith.external.helpers.DataTypeStringUtils;
import com.appsmith.external.helpers.MustacheHelper;
import com.appsmith.external.helpers.PluginUtils;
import com.appsmith.external.helpers.Stopwatch;
import com.appsmith.external.models.ActionConfiguration;
import com.appsmith.external.models.ActionExecutionRequest;
import com.appsmith.external.models.ActionExecutionResult;
import com.appsmith.external.models.Connection;
import com.appsmith.external.models.DBAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.external.models.DatasourceStructure;
import com.appsmith.external.models.DatasourceStructure.Template;
import com.appsmith.external.models.DatasourceTestResult;
import com.appsmith.external.models.Endpoint;
import com.appsmith.external.models.MustacheBindingToken;
import com.appsmith.external.models.Param;
import com.appsmith.external.models.ParsedDataType;
import com.appsmith.external.models.Property;
import com.appsmith.external.models.RequestParamDTO;
import com.appsmith.external.plugins.BasePlugin;
import com.appsmith.external.plugins.PluginExecutor;
import com.appsmith.external.plugins.SmartSubstitutionInterface;
import com.appsmith.util.PlatformDatastore;
import com.appsmith.util.RestrictedHostFilter;
import com.external.plugins.constants.MongoSpecialDataTypes;
import com.external.plugins.datatypes.MongoSpecificDataTypes;
import com.external.plugins.exceptions.MongoPluginError;
import com.external.plugins.exceptions.MongoPluginErrorMessages;
import com.external.plugins.utils.MongoErrorUtils;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.mongodb.ConnectionString;
import com.mongodb.DBRefCodecProvider;
import com.mongodb.MongoClientSettings;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoSocketWriteException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.ServerAddress;
import com.mongodb.client.gridfs.codecs.GridFSFileCodecProvider;
import com.mongodb.client.model.geojson.codecs.GeoJsonCodecProvider;
import com.mongodb.connection.ConnectionPoolSettings;
import com.mongodb.reactivestreams.client.MongoClient;
import com.mongodb.reactivestreams.client.MongoClients;
import com.mongodb.reactivestreams.client.MongoDatabase;
import io.micrometer.observation.ObservationRegistry;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.bson.codecs.BsonTypeClassMap;
import org.bson.codecs.BsonValueCodecProvider;
import org.bson.codecs.DocumentCodec;
import org.bson.codecs.DocumentCodecProvider;
import org.bson.codecs.IterableCodecProvider;
import org.bson.codecs.MapCodecProvider;
import org.bson.codecs.ValueCodecProvider;
import org.bson.codecs.configuration.CodecRegistries;
import org.bson.codecs.configuration.CodecRegistry;
import org.bson.conversions.Bson;
import org.json.JSONArray;
import org.json.JSONObject;
import org.pf4j.Extension;
import org.pf4j.PluginWrapper;
import org.reactivestreams.Publisher;
import org.springframework.util.CollectionUtils;
import org.springframework.util.StringUtils;
import reactor.core.observability.micrometer.Micrometer;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.appsmith.external.constants.ActionConstants.ACTION_CONFIGURATION_BODY;
import static com.appsmith.external.constants.spans.ce.ActionSpanCE.MONGO_OUTPUT_MONO;
import static com.appsmith.external.constants.spans.ce.ActionSpanCE.PLUGIN_EXECUTE_COMMON;
import static com.appsmith.external.helpers.PluginUtils.OBJECT_TYPE;
import static com.appsmith.external.helpers.PluginUtils.STRING_TYPE;
import static com.appsmith.external.helpers.PluginUtils.getDataValueSafelyFromFormData;
import static com.appsmith.external.helpers.PluginUtils.setDataValueSafelyInFormData;
import static com.appsmith.external.helpers.PluginUtils.setValueSafelyInFormData;
import static com.appsmith.external.helpers.PluginUtils.validConfigurationPresentInFormData;
import static com.external.plugins.constants.FieldName.AGGREGATE_PIPELINES;
import static com.external.plugins.constants.FieldName.BODY;
import static com.external.plugins.constants.FieldName.COUNT_QUERY;
import static com.external.plugins.constants.FieldName.DELETE_QUERY;
import static com.external.plugins.constants.FieldName.DISTINCT_QUERY;
import static com.external.plugins.constants.FieldName.FIND_PROJECTION;
import static com.external.plugins.constants.FieldName.FIND_QUERY;
import static com.external.plugins.constants.FieldName.FIND_SORT;
import static com.external.plugins.constants.FieldName.INSERT_DOCUMENT;
import static com.external.plugins.constants.FieldName.NATIVE_QUERY_PATH_DATA;
import static com.external.plugins.constants.FieldName.NATIVE_QUERY_PATH_STATUS;
import static com.external.plugins.constants.FieldName.SMART_SUBSTITUTION;
import static com.external.plugins.constants.FieldName.STRICT_VALUES;
import static com.external.plugins.constants.FieldName.SUCCESS;
import static com.external.plugins.constants.FieldName.UPDATE_OPERATION;
import static com.external.plugins.constants.FieldName.UPDATE_QUERY;
import static com.external.plugins.exceptions.MongoPluginErrorMessages.MONGO_CLIENT_NULL_ERROR_MSG;
import static com.external.plugins.utils.DatasourceUtils.KEY_PASSWORD;
import static com.external.plugins.utils.DatasourceUtils.KEY_URI_DEFAULT_DBNAME;
import static com.external.plugins.utils.DatasourceUtils.KEY_USERNAME;
import static com.external.plugins.utils.DatasourceUtils.MONGO_URI_REGEX;
import static com.external.plugins.utils.DatasourceUtils.buildClientURI;
import static com.external.plugins.utils.DatasourceUtils.buildURIFromExtractedInfo;
import static com.external.plugins.utils.DatasourceUtils.extractInfoFromConnectionStringURI;
import static com.external.plugins.utils.DatasourceUtils.hasNonEmptyURI;
import static com.external.plugins.utils.DatasourceUtils.hostsFromDatasourceConfiguration;
import static com.external.plugins.utils.DatasourceUtils.isAuthenticated;
import static com.external.plugins.utils.DatasourceUtils.isHostStringConnectionURI;
import static com.external.plugins.utils.DatasourceUtils.isUsingURI;
import static com.external.plugins.utils.MongoPluginUtils.convertMongoFormInputToRawCommand;
import static com.external.plugins.utils.MongoPluginUtils.generateTemplatesAndStructureForACollection;
import static com.external.plugins.utils.MongoPluginUtils.getDatabaseName;
import static com.external.plugins.utils.MongoPluginUtils.getRawQuery;
import static com.external.plugins.utils.MongoPluginUtils.isRawCommand;
import static java.lang.Boolean.FALSE;
import static java.lang.Boolean.TRUE;
import static java.util.Arrays.asList;
import static org.apache.logging.log4j.util.Strings.isBlank;

public class MongoPlugin extends BasePlugin {

    private static final Set<DBAuth.Type> VALID_AUTH_TYPES = Set.of(
            DBAuth.Type.SCRAM_SHA_1,
            DBAuth.Type.SCRAM_SHA_256,
            DBAuth.Type.MONGODB_CR // NOTE: Deprecated in the driver.
            );

    private static final String VALID_AUTH_TYPES_STR =
            VALID_AUTH_TYPES.stream().map(String::valueOf).collect(Collectors.joining(", "));

    /**
     * Key for the number of modified documents in an update command response.
     */
    public static final String N_MODIFIED = "nModified";

    /**
     * Key for write errors returned by MongoDB when a write operation fails.
     */
    public static final String WRITE_ERRORS = "writeErrors";

    /**
     * Key for write concern errors returned by MongoDB when a write concern fails.
     */
    public static final String WRITE_CONCERN_ERROR = "writeConcernError";

    private static final String VALUE = "value";

    private static final String VALUES = "values";

    private static final int TEST_DATASOURCE_TIMEOUT_SECONDS = 15;

    private static final String MOCK_DB_MOVIES_COLLECTION_NAME = "movies";

    /**
     * We use this regex to identify the $regex attribute and the respective argument provided:
     * e.g. {"code" : {$regex: value, $options: value}} / {"code" : {$regex: value}}
     * capturing the value group for regex.
     * e.g {"code" : {$regex: 8777}}, the substring "{$regex: 8777}" will be matched and " 8777" is captured for
     * further processing.
     * <p>
     * The regex runs over the whole substituted query, which can be large and is controlled by the caller. Every
     * quantifier is possessive so that a non-matching candidate fails without backtracking, and the match is anchored
     * on the opening brace so that the matcher never rescans the query.
     */
    private static final String mongo$regexWithNumberIdentifier =
            "\\{[\\s\\n]*+\\$regex[\\s\\n]*+:([\\s\\n]*+(?:(?:\\\"[/]*+)|(?:/[\\\"]*+)|)[-]?+[\\d]*+\\.?+[\\d]*+(?:(?:[/]*+\\\")|(?:[\\\"]*+/)|)[\\s\\n]*+)(?:,|\\})";

    /**
     * We use this regex to find usage of special Mongo data types like ObjectId(...) wrapped inside double quotes
     * e.g. "ObjectId(...)". Case for single quotes e.g. 'ObjectId(...)' is not added because the way client sends
     * back the data to the API server it would be extremely uncommon to encounter this case.
     * <p>
     * In the given regex E is replaced by the name of special data types before doing the match / find operation.
     * e.g. E will be replaced with ObjectId to find the occurrence of "ObjectId(...)" pattern.
     * <p>
     * Example: for "[\"ObjectId('xyz')\"]":
     * o group 1 will match "ObjectId('xyz')"
     * o group 2 will match ObjectId('xyz')
     * o group 3 will match 'xyz'
     * <p>
     * Group 3 is everything between the parentheses: a run of characters other than a parenthesis or a newline that
     * contains at least one argument character (a word character, '-', ':', '.', ',' or whitespace). The value
     * being matched is controlled by the caller, so every quantifier is possessive: a candidate that does not match
     * fails without backtracking, and a scan never runs past the next special type occurrence.
     */
    private static final String MONGODB_SPECIAL_TYPE_INSIDE_QUOTES_REGEX_TEMPLATE =
            "(\\\"(E\\(([^()\\n\\w\\-:.,\\s]*+[\\w\\-:.,\\s][^()\\n]*+)\\))\\\")";

    /**
     * Matches a value only when the complete value is one special Mongo data type literal, such as ObjectId('xyz')
     * or "ObjectId('xyz')". E is replaced by the name of the special data type. Group 1 is the optional double
     * quote around the literal. Group 2 is everything between the parentheses, with the same argument rule as
     * {@link #MONGODB_SPECIAL_TYPE_INSIDE_QUOTES_REGEX_TEMPLATE}. Every quantifier is possessive, so a value that
     * does not match fails without backtracking.
     */
    private static final String MONGODB_COMPLETE_SPECIAL_TYPE_REGEX_TEMPLATE =
            "\\s*+(\"?)E\\(([^()\\n\\w\\-:.,\\s]*+[\\w\\-:.,\\s][^()\\n]*+)\\)\\1\\s*+";

    private static final Map<MongoSpecialDataTypes, Pattern> COMPLETE_SPECIAL_TYPE_PATTERNS =
            new EnumMap<>(MongoSpecialDataTypes.class);

    static {
        for (MongoSpecialDataTypes specialType : MongoSpecialDataTypes.values()) {
            COMPLETE_SPECIAL_TYPE_PATTERNS.put(
                    specialType,
                    Pattern.compile(MONGODB_COMPLETE_SPECIAL_TYPE_REGEX_TEMPLATE.replace("E", specialType.name())));
        }
    }

    /**
     * The argument of a special data type that is written without quotes, such as Timestamp(1234, 1): two unsigned
     * integers of at most ten digits. Each integer must also fit in a signed 32-bit integer, which is the range
     * that the BSON parser accepts.
     */
    private static final Pattern UNQUOTED_SPECIAL_TYPE_ARGUMENT_PATTERN =
            Pattern.compile("(\\d{1,10}+)\\s*+,\\s*+(\\d{1,10}+)");

    /**
     * Limit on the nesting of an array or object value that is written with its special data type members. It
     * matches the default nesting limit of the JSON writer that serializes these values elsewhere.
     */
    private static final int MAX_VALUE_NESTING_DEPTH = 1000;

    /**
     * Parser mode for an array or object value that is written with its special data type members: permissive
     * syntax, but the value must end after the array or object. Text after it makes the parse fail, so the value is
     * not written as an array or object.
     */
    private static final int COMPLETE_VALUE_PARSER_MODE = net.minidev.json.parser.JSONParser.MODE_PERMISSIVE
            & ~net.minidev.json.parser.JSONParser.ACCEPT_TAILLING_DATA;

    /**
     * The character that the JSON parser reads as the end of its input. A value that contains it is not written as
     * an array or object, because the parser would stop at it and ignore the text after it.
     */
    private static final char JSON_PARSER_END_OF_INPUT = '\u001A';

    private static final int DATASOURCE_CONFIG_MONGO_URI_PROPERTY_INDEX = 1;

    private static final Integer MONGO_COMMAND_EXCEPTION_UNAUTHORIZED_ERROR_CODE = 13;

    private static final Set<String> bsonFields = new HashSet<>(asList(
            AGGREGATE_PIPELINES,
            COUNT_QUERY,
            DELETE_QUERY,
            DISTINCT_QUERY,
            FIND_QUERY,
            FIND_SORT,
            FIND_PROJECTION,
            INSERT_DOCUMENT,
            UPDATE_QUERY,
            UPDATE_OPERATION));

    private static final MongoErrorUtils mongoErrorUtils = MongoErrorUtils.getInstance();

    private static final CodecRegistry DEFAULT_REGISTRY = CodecRegistries.fromProviders(Arrays.asList(
            new ValueCodecProvider(),
            new IterableCodecProvider(),
            new BsonValueCodecProvider(),
            new DocumentCodecProvider(),
            new MapCodecProvider(),
            new DBRefCodecProvider(),
            new GeoJsonCodecProvider(),
            new GridFSFileCodecProvider()));

    private static final BsonTypeClassMap DEFAULT_BSON_TYPE_CLASS_MAP = new org.bson.codecs.BsonTypeClassMap();

    public MongoPlugin(PluginWrapper wrapper) {
        super(wrapper);
    }

    @Slf4j
    @Extension
    public static class MongoPluginExecutor implements PluginExecutor<MongoClient>, SmartSubstitutionInterface {
        private final ObservationRegistry observationRegistry;

        public MongoPluginExecutor(ObservationRegistry observationRegistry) {
            this.observationRegistry = observationRegistry;
        }

        private final Scheduler scheduler = Schedulers.boundedElastic();

        /**
         * Instead of using the default executeParametrized provided by pluginExecutor, this implementation affords an opportunity
         * also update the datasource and action configuration for pagination and some minor cleanup of the configuration before execution
         *
         * @param mongoClient             : This is the connection that is established to the data source. This connection is according
         *                                to the parameters in Datasource Configuration
         * @param executeActionDTO        : This is the data structure sent by the client during execute. This contains the params
         *                                which would be used for substitution
         * @param datasourceConfiguration : These are the configurations which have been used to create a Datasource from a Plugin
         * @param actionConfiguration     : These are the configurations which have been used to create an Action from a Datasource.
         */
        @Override
        public Mono<ActionExecutionResult> executeParameterized(
                MongoClient mongoClient,
                ExecuteActionDTO executeActionDTO,
                DatasourceConfiguration datasourceConfiguration,
                ActionConfiguration actionConfiguration) {

            log.debug(Thread.currentThread().getName() + ": executeParameterized() called for Mongo plugin.");
            final Map<String, Object> formData = actionConfiguration.getFormData();
            List<Map.Entry<String, String>> parameters = new ArrayList<>();

            Boolean smartBsonSubstitution = TRUE;

            Object smartSubstitutionObject =
                    PluginUtils.getDataValueSafelyFromFormData(formData, SMART_SUBSTITUTION, OBJECT_TYPE, TRUE);
            if (smartSubstitutionObject instanceof Boolean) {
                smartBsonSubstitution = (Boolean) smartSubstitutionObject;
            } else if (smartSubstitutionObject instanceof String) {
                // Older UI configuration used to set this value as a string which may/may not be castable to a boolean
                // directly. This is to ensure we are backward compatible
                smartBsonSubstitution = Boolean.parseBoolean((String) smartSubstitutionObject);
            }

            // Strict values come from the stored action, never from the execute request.
            final boolean strictValues = isStrictValues(formData);
            if (strictValues && !TRUE.equals(smartBsonSubstitution)) {
                // Without smart substitution, bound values go into the query as written. Strict values cannot be
                // checked then, so refuse the query.
                return Mono.error(new AppsmithPluginException(
                        AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                        MongoPluginErrorMessages.STRICT_VALUES_NEED_SMART_SUBSTITUTION_ERROR_MSG));
            }

            // Smartly substitute in formData.body and replace all the bindings with values.
            if (TRUE.equals(smartBsonSubstitution)) {

                // If not raw, then it must be form input.
                if (!isRawCommand(formData)) {
                    smartSubstituteFormCommand(formData, executeActionDTO.getParams(), parameters, strictValues);
                } else {
                    // For raw queries do smart replacements in BSON body
                    final Object body = PluginUtils.getDataValueSafelyFromFormData(formData, BODY, OBJECT_TYPE);
                    if (body != null) {
                        String updatedRawQuery = smartSubstituteBSON(
                                (String) body, executeActionDTO.getParams(), parameters, strictValues);
                        setDataValueSafelyInFormData(formData, BODY, updatedRawQuery);
                    }
                }
            }

            prepareConfigurationsForExecution(executeActionDTO, actionConfiguration, datasourceConfiguration);

            // In case the input type is form instead of raw, parse the same into BSON command
            String parsedRawCommand = convertMongoFormInputToRawCommand(actionConfiguration);
            if (parsedRawCommand != null) {
                setDataValueSafelyInFormData(formData, BODY, parsedRawCommand);
            }

            actionConfiguration.setFormData(formData);

            return this.executeCommon(mongoClient, datasourceConfiguration, actionConfiguration, parameters)
                    .tag("plugin", this.getClass().getName())
                    .name(PLUGIN_EXECUTE_COMMON)
                    .tap(Micrometer.observation(observationRegistry));
        }

        /**
         * For reference on creating the json queries for Mongo please head to
         * https://docs.huihoo.com/mongodb/3.4/reference/command/index.html
         *
         * @param mongoClient             : This is the connection that is established to the data source. This connection is according
         *                                to the parameters in Datasource Configuration
         * @param datasourceConfiguration : These are the configurations which have been used to create a Datasource from a Plugin
         * @param actionConfiguration     : These are the configurations which have been used to create an Action from a Datasource.
         * @return Result data from executing the action's query.
         */
        public Mono<ActionExecutionResult> executeCommon(
                MongoClient mongoClient,
                DatasourceConfiguration datasourceConfiguration,
                ActionConfiguration actionConfiguration,
                List<Map.Entry<String, String>> parameters) {

            log.debug(Thread.currentThread().getName() + ": executeCommon() called for Mongo plugin.");
            if (mongoClient == null) {
                log.debug("Encountered null connection in MongoDB plugin. Reporting back.");
                throw new StaleConnectionException(MONGO_CLIENT_NULL_ERROR_MSG);
            }
            Mono<Document> mongoOutputMono;
            ActionExecutionResult result = new ActionExecutionResult();
            String query;
            List<RequestParamDTO> requestParams;
            try {
                log.debug(Thread.currentThread().getName() + ": mongoClient.getDatabase from Mongo plugin.");
                MongoDatabase database = mongoClient.getDatabase(getDatabaseName(datasourceConfiguration));

                final Map<String, Object> formData = actionConfiguration.getFormData();

                query = PluginUtils.getDataValueSafelyFromFormData(formData, BODY, STRING_TYPE);
                Bson command = Document.parse(query);

                mongoOutputMono = Mono.from(database.runCommand(command));
                requestParams = List.of(new RequestParamDTO(ACTION_CONFIGURATION_BODY, query, null, null, null));
            } catch (Exception error) {
                return Mono.error(new AppsmithPluginException(
                        MongoPluginError.QUERY_EXECUTION_FAILED,
                        MongoPluginErrorMessages.QUERY_EXECUTION_FAILED_ERROR_MSG,
                        error));
            }

            Instant requestedAt = Instant.now();
            return mongoOutputMono
                    .name(MONGO_OUTPUT_MONO)
                    .tap(Micrometer.observation(observationRegistry))
                    .onErrorMap(
                            MongoTimeoutException.class,
                            error -> new AppsmithPluginException(
                                    AppsmithPluginError.PLUGIN_QUERY_TIMEOUT_ERROR, error.getMessage()))
                    .onErrorMap(
                            MongoCommandException.class,
                            error -> new AppsmithPluginException(
                                    error,
                                    AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                                    MongoPluginErrorMessages.QUERY_INVALID_ERROR_MSG))
                    /**
                     * This is to catch the cases when Mongo connection pool closes for some reason and hence throws
                     * IllegalStateException when query is run.
                     * Ref: https://github.com/appsmithorg/appsmith/issues/15548
                     */
                    .onErrorMap(IllegalStateException.class, error -> new StaleConnectionException(error.getMessage()))
                    // This is an experimental fix to handle the scenario where after a period of inactivity, the mongo
                    // database drops the connection which makes the client throw the following exception.
                    .onErrorMap(
                            MongoSocketWriteException.class, error -> new StaleConnectionException(error.getMessage()))
                    .flatMap(mongoOutput -> {
                        try {
                            /*
                             * Added Custom codec for JSON conversion since MongoDB Reactive API does not support
                             * processing of DbRef Object.
                             * https://github.com/spring-projects/spring-data-mongodb/issues/3015 : Mark Paluch commented
                             */
                            DocumentCodec documentCodec =
                                    new DocumentCodec(DEFAULT_REGISTRY, DEFAULT_BSON_TYPE_CLASS_MAP);

                            JSONObject outputJson = new JSONObject(mongoOutput.toJson(documentCodec));

                            // The output json contains the key "ok". This is the status of the command
                            BigInteger status = outputJson.getBigInteger("ok");
                            JSONArray headerArray = new JSONArray();

                            if (BigInteger.ONE.equals(status)) {
                                result.setIsExecutionSuccess(true);
                                result.setDataTypes(List.of(
                                        new ParsedDataType(DisplayDataType.JSON),
                                        new ParsedDataType(DisplayDataType.RAW)));

                                /*
                                 For the `findAndModify` command, we don't get the count of modifications made. Instead,
                                 we either get the modified new value or the pre-modified old value (depending on the
                                 `new` field in the command. Let's return that value to the user.
                                */
                                if (outputJson.has(VALUE)) {
                                    log.debug(Thread.currentThread().getName()
                                            + ": objectMapper.readTree.VALUE from Mongo plugin.");
                                    Stopwatch processStopwatch =
                                            new Stopwatch("Mongo Plugin objectMapper readTree.VALUE");
                                    result.setBody(objectMapper.readTree(
                                            cleanUp(new JSONObject().put(VALUE, outputJson.get(VALUE)))
                                                    .toString()));
                                    processStopwatch.stopAndLogTimeInMillis();
                                }

                                /*
                                 The json contains key "cursor" when find command was issued and there are 1 or more
                                 results. In case there are no results for find, this key is not present in the result json.
                                */
                                if (outputJson.has("cursor")) {
                                    log.debug(Thread.currentThread().getName()
                                            + ": objectMapper.readTree.CURSOR from Mongo plugin.");
                                    Stopwatch processStopwatch =
                                            new Stopwatch("Mongo Plugin objectMapper readTree.CURSOR");
                                    JSONArray outputResult = (JSONArray) cleanUp(
                                            outputJson.getJSONObject("cursor").getJSONArray("firstBatch"));
                                    result.setBody(objectMapper.readTree(outputResult.toString()));
                                    processStopwatch.stopAndLogTimeInMillis();
                                }

                                /*
                                 The json contains key "n" when insert/update command is issued. "n" for update
                                 signifies the no of documents selected for update. "n" in case of insert signifies the
                                 number of documents inserted.
                                */
                                if (outputJson.has("n")) {
                                    log.debug(Thread.currentThread().getName()
                                            + ": objectMapper.readTree.N from Mongo plugin.");
                                    Stopwatch processStopwatch = new Stopwatch("Mongo Plugin objectMapper readTree.N");
                                    JSONObject body = new JSONObject().put("n", outputJson.getBigInteger("n"));
                                    if (outputJson.has(WRITE_ERRORS)) {
                                        body.put(WRITE_ERRORS, cleanUp(outputJson.get(WRITE_ERRORS)));
                                    }
                                    if (outputJson.has(WRITE_CONCERN_ERROR)) {
                                        body.put(WRITE_CONCERN_ERROR, cleanUp(outputJson.get(WRITE_CONCERN_ERROR)));
                                    }
                                    result.setBody(objectMapper.readTree(body.toString()));
                                    processStopwatch.stopAndLogTimeInMillis();
                                    headerArray.put(body);
                                }

                                /*
                                 The json key contains key "nModified" in case of update command. This signifies the no of
                                 documents updated.
                                */
                                if (outputJson.has(N_MODIFIED)) {
                                    log.debug(Thread.currentThread().getName()
                                            + ": objectMapper.readTree.N_MODIFIED from Mongo plugin.");
                                    Stopwatch processStopwatch =
                                            new Stopwatch("Mongo Plugin objectMapper readTree.N_MODIFIED");
                                    JSONObject body =
                                            new JSONObject().put(N_MODIFIED, outputJson.getBigInteger(N_MODIFIED));
                                    if (outputJson.has(WRITE_ERRORS)) {
                                        body.put(WRITE_ERRORS, cleanUp(outputJson.get(WRITE_ERRORS)));
                                    }
                                    if (outputJson.has(WRITE_CONCERN_ERROR)) {
                                        body.put(WRITE_CONCERN_ERROR, cleanUp(outputJson.get(WRITE_CONCERN_ERROR)));
                                    }
                                    result.setBody(objectMapper.readTree(body.toString()));
                                    processStopwatch.stopAndLogTimeInMillis();
                                    headerArray.put(body);
                                }

                                /*
                                 When writeErrors or writeConcernError exists in the output JSON for commands where
                                 neither "n" nor "nModified" is present, include them in the result body.
                                */
                                if ((outputJson.has(WRITE_ERRORS) || outputJson.has(WRITE_CONCERN_ERROR))
                                        && !outputJson.has("n")
                                        && !outputJson.has(N_MODIFIED)) {
                                    JSONObject body = new JSONObject();
                                    if (outputJson.has(WRITE_ERRORS)) {
                                        body.put(WRITE_ERRORS, cleanUp(outputJson.get(WRITE_ERRORS)));
                                    }
                                    if (outputJson.has(WRITE_CONCERN_ERROR)) {
                                        body.put(WRITE_CONCERN_ERROR, cleanUp(outputJson.get(WRITE_CONCERN_ERROR)));
                                    }
                                    result.setBody(objectMapper.readTree(body.toString()));
                                    headerArray.put(body);
                                }

                                /*
                                 The json contains key "values" when distinct command is used.
                                */
                                if (outputJson.has(VALUES)) {
                                    JSONArray outputResult = (JSONArray) cleanUp(outputJson.getJSONArray(VALUES));

                                    log.debug(Thread.currentThread().getName()
                                            + ": objectMapper.createObjectNode from Mongo plugin.");
                                    Stopwatch processStopwatch =
                                            new Stopwatch("Mongo Plugin objectMapper createObjectNode");
                                    ObjectNode resultNode = objectMapper.createObjectNode();
                                    processStopwatch.stopAndLogTimeInMillis();

                                    // Create a JSON structure with the results stored with a key to abide by the
                                    // Server-Client contract of only sending array of objects in result.
                                    Stopwatch processStopwatch1 =
                                            new Stopwatch("Mongo Plugin objectMapper readTree outputResult");
                                    resultNode.putArray(VALUES).addAll((ArrayNode)
                                            objectMapper.readTree(outputResult.toString()));
                                    processStopwatch1.stopAndLogTimeInMillis();

                                    Stopwatch processStopwatch2 =
                                            new Stopwatch("Mongo Plugin objectMapper readTree resultNode");
                                    result.setBody(objectMapper.readTree(resultNode.toString()));
                                    processStopwatch2.stopAndLogTimeInMillis();
                                }

                                /*
                                TODO Go through all the possible fields that are returned in the output JSON and add all the fields
                                 that are important to the headerArray.
                                 */
                            }

                            JSONObject statusJson = new JSONObject().put("ok", status);
                            headerArray.put(statusJson);
                            log.debug(Thread.currentThread().getName() + ": objectMapper readTree for Mongo plugin.");
                            Stopwatch processStopwatch = new Stopwatch("Mongo Plugin objectMapper readTree");
                            result.setHeaders(objectMapper.readTree(headerArray.toString()));
                            processStopwatch.stopAndLogTimeInMillis();
                        } catch (JsonProcessingException e) {
                            return Mono.error(new AppsmithPluginException(
                                    MongoPluginError.QUERY_EXECUTION_FAILED,
                                    MongoPluginErrorMessages.QUERY_EXECUTION_FAILED_ERROR_MSG,
                                    e.getMessage()));
                        }

                        return Mono.just(result);
                    })
                    .onErrorResume(error -> {
                        if (error instanceof StaleConnectionException) {
                            log.error("The mongo connection seems to have been invalidated or doesn't exist anymore");
                            return Mono.error(error);
                        } else if (!(error instanceof AppsmithPluginException)) {
                            error = new AppsmithPluginException(
                                    MongoPluginError.QUERY_EXECUTION_FAILED,
                                    MongoPluginErrorMessages.QUERY_EXECUTION_FAILED_ERROR_MSG,
                                    error);
                        }
                        ActionExecutionResult actionExecutionResult = new ActionExecutionResult();
                        actionExecutionResult.setIsExecutionSuccess(false);
                        actionExecutionResult.setErrorInfo(error, mongoErrorUtils);
                        return Mono.just(actionExecutionResult);
                    })
                    // Now set the request in the result to be returned to the server
                    .map(actionExecutionResult -> {
                        log.debug(Thread.currentThread().getName()
                                + ": building actionExecutionResult from Mongo plugin.");
                        ActionExecutionRequest request = new ActionExecutionRequest();
                        request.setQuery(query);
                        if (!CollectionUtils.isEmpty(parameters)) {
                            final Map<String, Object> requestData = new HashMap<>();
                            requestData.put("smart-substitution-parameters", parameters);
                            request.setProperties(requestData);
                        }
                        if (request.getRequestedAt() == null) {
                            request.setRequestedAt(requestedAt);
                        }
                        request.setRequestParams(requestParams);
                        actionExecutionResult.setRequest(request);
                        return actionExecutionResult;
                    })
                    .subscribeOn(scheduler);
        }

        /**
         * This method is part of the pre-processing of the replacement value before the final substitution that
         * happens as part of smart substitution process.
         *
         * @param replacementValue - value to be substituted
         * @param dataType         - the expected datatype of the value
         * @return - updated replacement value
         */
        @Override
        public String sanitizeReplacement(String replacementValue, DataType dataType) {
            log.debug(Thread.currentThread().getName() + ": sanitizeReplacement() called for Mongo plugin.");

            if (DataType.BSON_SPECIAL_DATA_TYPES.equals(dataType)) {
                /*
                 The common handling in `jsonSmartReplacementPlaceholderWithValue(...)` passes a value of this type
                 on as it is. It is written here as the special data type literal that the complete value stands
                 for, and prepared for replacement with Matcher.quoteReplacement(...). A value that is not one
                 complete literal is refused.
                */
                final String literal = renderCompleteSpecialTypeLiteral(replacementValue)
                        .orElseThrow(() -> new AppsmithPluginException(
                                AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                                MongoPluginErrorMessages.SPECIAL_TYPE_LITERAL_EXPECTED_ERROR_MSG));
                return Matcher.quoteReplacement(literal);
            }

            if (DataType.BSON.equals(dataType)) {
                // A raw BSON value is query text already, so special data types inside it are unwrapped in place.
                return removeOrAddQuotesAroundMongoDBSpecialTypes(replacementValue);
            }

            // Every other value has been escaped for its data type and is written as it is.
            return replacementValue;
        }

        /**
         * Returns the special Mongo data type literal that the complete value stands for, or empty when the value
         * is anything else. ObjectId('xyz'), "ObjectId('xyz')" and ObjectId(\"xyz\") all return ObjectId("xyz").
         * The argument of a type that takes a quoted argument is written as a JSON string. The argument of a type
         * that takes an unquoted argument must be two unsigned integers.
         *
         * @param value - complete value of a binding, or of one member of an array or object binding
         * @return - the literal to write into the query
         */
        static Optional<String> renderCompleteSpecialTypeLiteral(String value) {
            if (value == null || value.indexOf('(') < 0) {
                return Optional.empty();
            }
            for (Map.Entry<MongoSpecialDataTypes, Pattern> entry : COMPLETE_SPECIAL_TYPE_PATTERNS.entrySet()) {
                final Matcher matcher = entry.getValue().matcher(value);
                if (!matcher.matches()) {
                    continue;
                }
                final MongoSpecialDataTypes specialType = entry.getKey();
                final String argument = stripQuoteWrapper(matcher.group(2));
                if (argument.isEmpty()) {
                    return Optional.empty();
                }
                if (specialType.isQuotesRequiredAroundParameter()) {
                    try {
                        return Optional.of(specialType.name() + "(" + objectMapper.writeValueAsString(argument) + ")");
                    } catch (JsonProcessingException e) {
                        throw new AppsmithPluginException(
                                AppsmithPluginError.PLUGIN_JSON_PARSE_ERROR, argument, e.getMessage());
                    }
                }
                final Matcher unquotedArgument = UNQUOTED_SPECIAL_TYPE_ARGUMENT_PATTERN.matcher(argument);
                if (!unquotedArgument.matches()
                        || Long.parseLong(unquotedArgument.group(1)) > Integer.MAX_VALUE
                        || Long.parseLong(unquotedArgument.group(2)) > Integer.MAX_VALUE) {
                    return Optional.empty();
                }
                return Optional.of(specialType.name() + "(" + argument + ")");
            }
            return Optional.empty();
        }

        /**
         * Writes an array or object value as JSON. A string member is written as a special Mongo data type literal
         * when the complete member is one such literal. Every other member is written as a JSON value, so a string
         * member stays one string.
         *
         * @param value - array or object value of a binding
         * @return - text to write into the query
         */
        private static String writeJsonWithSpecialTypeMembers(String value) {
            final Object parsed;
            try {
                parsed = new net.minidev.json.parser.JSONParser(COMPLETE_VALUE_PARSER_MODE).parse(value);
            } catch (net.minidev.json.parser.ParseException e) {
                throw new AppsmithPluginException(AppsmithPluginError.PLUGIN_JSON_PARSE_ERROR, value, e.getMessage());
            }
            if (!(parsed instanceof Map<?, ?>) && !(parsed instanceof List<?>)) {
                throw new AppsmithPluginException(
                        AppsmithPluginError.PLUGIN_JSON_PARSE_ERROR,
                        value,
                        MongoPluginErrorMessages.ARRAY_OR_OBJECT_EXPECTED_ERROR_MSG);
            }
            final StringBuilder json = new StringBuilder(value.length() + 16);
            try {
                appendJsonWithSpecialTypeMembers(json, parsed, 0);
            } catch (JsonProcessingException e) {
                throw new AppsmithPluginException(AppsmithPluginError.PLUGIN_JSON_PARSE_ERROR, value, e.getMessage());
            }
            return json.toString();
        }

        private static void appendJsonWithSpecialTypeMembers(StringBuilder json, Object node, int depth)
                throws JsonProcessingException {
            if (depth > MAX_VALUE_NESTING_DEPTH) {
                throw new AppsmithPluginException(
                        AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                        MongoPluginErrorMessages.VALUE_NESTED_TOO_DEEP_ERROR_MSG);
            }
            if (node instanceof Map<?, ?> map) {
                json.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> entry : map.entrySet()) {
                    if (!first) {
                        json.append(',');
                    }
                    first = false;
                    json.append(objectMapper.writeValueAsString(String.valueOf(entry.getKey())));
                    json.append(':');
                    appendJsonWithSpecialTypeMembers(json, entry.getValue(), depth + 1);
                }
                json.append('}');
            } else if (node instanceof List<?> list) {
                json.append('[');
                boolean first = true;
                for (Object item : list) {
                    if (!first) {
                        json.append(',');
                    }
                    first = false;
                    appendJsonWithSpecialTypeMembers(json, item, depth + 1);
                }
                json.append(']');
            } else if (node instanceof String text) {
                final Optional<String> literal = renderCompleteSpecialTypeLiteral(text);
                json.append(literal.isPresent() ? literal.get() : objectMapper.writeValueAsString(text));
            } else {
                json.append(objectMapper.writeValueAsString(node));
            }
        }

        /**
         * Returns true when the value is a JSON array or object that has at least one string member, at any depth,
         * that is one complete special Mongo data type literal.
         */
        private static boolean isArrayOrObjectWithSpecialTypeMember(String value) {
            final String trimmed = value == null ? "" : value.trim();
            final boolean isArrayText = trimmed.startsWith("[") && trimmed.endsWith("]");
            final boolean isObjectText = trimmed.startsWith("{") && trimmed.endsWith("}");
            if ((!isArrayText && !isObjectText)
                    || trimmed.indexOf('(') < 0
                    || trimmed.indexOf(JSON_PARSER_END_OF_INPUT) >= 0) {
                return false;
            }
            final Object parsed;
            try {
                parsed = new net.minidev.json.parser.JSONParser(COMPLETE_VALUE_PARSER_MODE).parse(trimmed);
            } catch (net.minidev.json.parser.ParseException e) {
                return false;
            }
            if (!(parsed instanceof List<?>) && !(parsed instanceof Map<?, ?>)) {
                return false;
            }
            final Deque<Object> pending = new ArrayDeque<>();
            pending.push(parsed);
            while (!pending.isEmpty()) {
                final Object node = pending.pop();
                if (node instanceof Map<?, ?> map) {
                    map.values().stream().filter(item -> item != null).forEach(pending::push);
                } else if (node instanceof List<?> list) {
                    list.stream().filter(item -> item != null).forEach(pending::push);
                } else if (node instanceof String text
                        && renderCompleteSpecialTypeLiteral(text).isPresent()) {
                    return true;
                }
            }
            return false;
        }

        /**
         * This method returns ActionConfiguration object required in order to generate schema preview data
         * to be shown on datasource review page.
         *
         * @param queryTemplate - query template of the selected schema collection
         * @param isMock        - if the datasource is mock
         * @return - ActionConfig object
         */
        @Override
        public ActionConfiguration getSchemaPreviewActionConfig(Template queryTemplate, Boolean isMock) {

            log.debug(Thread.currentThread().getName() + ": getSchemaPreviewActionConfig() called for Mongo plugin.");
            // For mongo, currently this experiment will only exist for mock DB movies
            // Later on we can extend it for all mongo datasources
            if (isMock) {
                ActionConfiguration actionConfig = new ActionConfiguration();
                // Sets query formData
                Map<String, Object> queryConfig = (Map<String, Object>) queryTemplate.getConfiguration();

                setDataValueSafelyInFormData(queryConfig, SMART_SUBSTITUTION, false);
                setDataValueSafelyInFormData(queryConfig, FIND_QUERY, "");

                actionConfig.setFormData(queryConfig);

                // Sets prepared statement to false
                Property preparedStatement = new Property();
                preparedStatement.setValue(false);
                List<Property> pluginSpecifiedTemplates = new ArrayList<Property>();
                pluginSpecifiedTemplates.add(preparedStatement);
                actionConfig.setPluginSpecifiedTemplates(pluginSpecifiedTemplates);
                return actionConfig;
            } else {
                return null;
            }
        }

        /**
         * This method is meant to remove extra quotes around the MongoDB special types like `ObjectId(...)` string.
         * E.g. if the input query is "... {$in: [\"ObjectId(\"123\")\"]}" then the output query will be "... {$in:
         * [ObjectId(\"123\")]}".
         * Please note that it may also add quotes around the data type arguments if required. e.g. "ObjectId(xyz)"
         * -> "ObjectId(\"xyz\")"
         *
         * @param query - input query
         * @return - query obtained after removing/adding quotes around MongoDB special types string.
         */
        private String removeOrAddQuotesAroundMongoDBSpecialTypes(String query) {
            // Iterating over MongoDB types and creating a regex for every one of them
            for (MongoSpecialDataTypes specialType : MongoSpecialDataTypes.values()) {
                final String regex = MONGODB_SPECIAL_TYPE_INSIDE_QUOTES_REGEX_TEMPLATE.replace("E", specialType.name());
                final Matcher matcher = Pattern.compile(regex).matcher(query);
                final StringBuilder updatedQuery = new StringBuilder(query.length());

                while (matcher.find()) {
                    /*
                     Each match is a special data type wrapped within double quotes e.g. "ObjectId('someId')":
                       o Group 1 = "ObjectId('someId')"
                       o Group 2 = ObjectId('someId')
                       o Group 3 = 'someId'
                     The match is rewritten in place as ObjectId("someId"). Every match is handled exactly once, so the
                     cost is linear in the length of the query and text outside a match is never touched.
                    */
                    String argument = stripQuoteWrapper(matcher.group(3));
                    if (argument.isEmpty()) {
                        continue;
                    }
                    if (specialType.isQuotesRequiredAroundParameter()) {
                        try {
                            argument = objectMapper.writeValueAsString(argument);
                        } catch (JsonProcessingException e) {
                            throw new AppsmithPluginException(
                                    AppsmithPluginError.PLUGIN_JSON_PARSE_ERROR, argument, e.getMessage());
                        }
                    }
                    matcher.appendReplacement(
                            updatedQuery, Matcher.quoteReplacement(specialType.name() + "(" + argument + ")"));
                }
                matcher.appendTail(updatedQuery);
                query = updatedQuery.toString();
            }
            return query;
        }

        /**
         * Returns the argument of a special data type without the quote wrapper that the client may have put around
         * it. The wrapper is a single or double quote, optionally preceded by backslashes, that opens and closes the
         * argument in the same way: 'xyz', "xyz", \"xyz\" or \\"xyz\\" all return xyz. An argument without such a
         * wrapper is returned trimmed and otherwise unchanged, so Timestamp(1234, 1) keeps its complete argument.
         *
         * @param argument - text between the parentheses of a special data type
         * @return - the argument without its quote wrapper
         */
        private static String stripQuoteWrapper(String argument) {
            final String trimmed = argument.trim();
            int backslashes = 0;
            while (backslashes < trimmed.length() && trimmed.charAt(backslashes) == '\\') {
                backslashes++;
            }
            if (backslashes >= trimmed.length()) {
                return trimmed;
            }
            final char quote = trimmed.charAt(backslashes);
            if (quote != '\'' && quote != '"') {
                return trimmed;
            }
            final int innerStart = backslashes + 1;
            final int innerEnd = trimmed.length() - 1 - backslashes;
            if (innerEnd < innerStart || trimmed.charAt(trimmed.length() - 1) != quote) {
                return trimmed;
            }
            for (int i = innerEnd; i < trimmed.length() - 1; i++) {
                if (trimmed.charAt(i) != '\\') {
                    return trimmed;
                }
            }
            return trimmed.substring(innerStart, innerEnd);
        }

        private String smartSubstituteBSON(
                String rawQuery, List<Param> params, List<Map.Entry<String, String>> parameters, boolean strictValues)
                throws AppsmithPluginException {

            // First extract all the bindings in order
            List<MustacheBindingToken> mustacheKeysInOrder = MustacheHelper.extractMustacheKeysInOrder(rawQuery);
            // Replace all the bindings with a ? as expected in a prepared statement.
            String updatedQuery = MustacheHelper.replaceMustacheWithPlaceholder(rawQuery, mustacheKeysInOrder);

            // `strictValues` goes first. The interface appends the matching Param as the last argument.
            updatedQuery = (String)
                    smartSubstitutionOfBindings(updatedQuery, mustacheKeysInOrder, params, parameters, strictValues);

            updatedQuery = makeMongoRegexSubstitutionValid(updatedQuery);

            return updatedQuery;
        }

        private static StringBuilder makeValidForRegex(String value) {

            StringBuilder valueSB = new StringBuilder(value.trim());

            char quote = '\"';
            char forwardSlash = '/';
            if (valueSB.charAt(0) != quote && valueSB.charAt(0) != forwardSlash) {
                valueSB.insert(0, quote);
                // adds quote at the end of the line
                valueSB.append(quote);
            }

            return valueSB;
        }

        /**
         * Returns the positions of the query that are inside a string literal. A string literal starts at a single
         * or double quote and ends at the next occurrence of the same quote that has no backslash before it. The
         * position of the closing quote counts as inside, and the position of the opening quote does not. A quote
         * inside a regex literal, such as /O'Reilly/, does not start a string literal. The scan reads each character
         * a bounded number of times, so its cost is linear in the length of the query.
         *
         * @param query - query text
         * @return - one bit per character of the query, set when the character is inside a string literal
         */
        private static BitSet findStringLiteralPositions(String query) {
            final BitSet inside = new BitSet(query.length());
            char openQuote = 0;
            // Where the last regex literal search stopped without a closing slash. A slash before this position was
            // escaped in that search, and a search from it would stop at the same position, so it is not repeated.
            int unclosedRegexSearchStop = -1;
            for (int i = 0; i < query.length(); i++) {
                final char current = query.charAt(i);
                if (openQuote == 0) {
                    if (current == '"' || current == '\'') {
                        openQuote = current;
                    } else if (current == '/' && i > unclosedRegexSearchStop) {
                        final int regexLiteralStop = findRegexLiteralStop(query, i);
                        if (regexLiteralStop < query.length() && query.charAt(regexLiteralStop) == '/') {
                            i = regexLiteralStop;
                        } else {
                            unclosedRegexSearchStop = regexLiteralStop;
                        }
                    }
                    continue;
                }
                inside.set(i);
                if (current == '\\') {
                    // The next character is escaped, so it cannot close the string literal.
                    i++;
                    if (i < query.length()) {
                        inside.set(i);
                    }
                } else if (current == openQuote) {
                    openQuote = 0;
                }
            }
            return inside;
        }

        /**
         * Returns the position where the search for the end of the regex literal that starts at the given slash
         * stops: the closing slash, a line break, or the end of the query. A slash that has a backslash before it
         * does not close the literal.
         */
        private static int findRegexLiteralStop(String query, int start) {
            for (int i = start + 1; i < query.length(); i++) {
                final char current = query.charAt(i);
                if (current == '\n' || current == '\r') {
                    return i;
                }
                if (current == '\\') {
                    i++;
                } else if (current == '/') {
                    return i;
                }
            }
            return query.length();
        }

        /**
         * Smart Substitution Helper for mongo regex: Regex takes pattern as "<pattern>" or /<pattern>/,
         * Rest are not illegal arguments to the $regex attribute in mongo.
         * @Param: Smart substituted query string.
         * @Returns: Updated query string.
         */
        private static String makeMongoRegexSubstitutionValid(String inputQuery) {

            int startIndex = 0;
            StringBuilder inputQuerySB = new StringBuilder();

            Pattern mongo$regexIdentifierPattern = Pattern.compile(mongo$regexWithNumberIdentifier);
            Matcher mongo$regexIdentifierMatcher = mongo$regexIdentifierPattern.matcher(inputQuery);

            BitSet insideStringLiteral = null;

            while (mongo$regexIdentifierMatcher.find()) {

                // Text inside a string literal is a value. It is never rewritten.
                if (insideStringLiteral == null) {
                    insideStringLiteral = findStringLiteralPositions(inputQuery);
                }
                final int firstInsideStringLiteral =
                        insideStringLiteral.nextSetBit(mongo$regexIdentifierMatcher.start());
                if (firstInsideStringLiteral >= 0 && firstInsideStringLiteral < mongo$regexIdentifierMatcher.end(1)) {
                    continue;
                }

                StringBuilder valueSB;
                try {
                    valueSB = makeValidForRegex(mongo$regexIdentifierMatcher.group(1));

                } catch (StringIndexOutOfBoundsException e) {
                    // when the match group detected is of length zero this error is thrown;
                    return inputQuery;
                } catch (Exception e) {
                    return inputQuery;
                }

                // groups are discovered in greedy manner hence it's sorted by default
                // a sub-group within a big group could be due to the regex arguments provide by user hence will not
                // parse that
                if (startIndex > mongo$regexIdentifierMatcher.start()) {
                    // the matcher walks greedily to find the pattern, if there is a group overlapping with other group
                    // means that it's a subquery, and it's not meant to be parsed.
                    continue;
                }
                inputQuerySB.append(inputQuery.substring(startIndex, mongo$regexIdentifierMatcher.start(1)));
                inputQuerySB.append(valueSB);
                startIndex = mongo$regexIdentifierMatcher.end(1);
            }

            inputQuerySB.append(inputQuery.substring(startIndex));

            return inputQuerySB.toString();
        }

        /**
         * !!!WARNING!!! : formData gets updated as part of this flow (and hence is not being returned)
         * This function replaces the mustache variables using smart substitution and updates the existing formData
         * with the values post substitution
         */
        private void smartSubstituteFormCommand(
                Map<String, Object> formData,
                List<Param> params,
                List<Map.Entry<String, String>> parameters,
                boolean strictValues)
                throws AppsmithPluginException {

            for (String bsonField : bsonFields) {
                if (validConfigurationPresentInFormData(formData, bsonField)) {
                    String preSmartSubValue =
                            PluginUtils.getDataValueSafelyFromFormData(formData, bsonField, STRING_TYPE);
                    String postSmartSubValue = smartSubstituteBSON(preSmartSubValue, params, parameters, strictValues);
                    setDataValueSafelyInFormData(formData, bsonField, postSmartSubValue);
                }
            }
        }

        @Override
        public Mono<MongoClient> datasourceCreate(DatasourceConfiguration datasourceConfiguration) {
            /*
             TODO: ReadOnly seems to be not supported at the driver level. The recommendation is to connect with
              a user that doesn't have write permissions on the database.
              Ref: https://api.mongodb.com/java/2.13/com/mongodb/DB.html#setReadOnly-java.lang.Boolean-
            */
            log.debug(Thread.currentThread().getName() + ": datasourceCreate() called for Mongo plugin.");
            return Mono.fromCallable(() -> {
                        log.debug(Thread.currentThread().getName() + ": buildClientURI called from Mongo plugin.");
                        final String uriString = buildClientURI(datasourceConfiguration);
                        // Every host the datasource names, and every host the driver reads from the connection
                        // string, is checked against the restricted-host policy before the client exists, unless an
                        // operator turned the policy off (MongoHostPolicy). The driver connects lazily, so the
                        // resolver installed by buildClientSettings judges every address the driver dials at
                        // connect time.
                        final boolean policyEnforced = MongoHostPolicy.isEnforced();
                        if (policyEnforced) {
                            assertHostsAllowed(datasourceConfiguration);
                        }
                        final ConnectionString connectionString = new ConnectionString(uriString);
                        if (policyEnforced) {
                            assertHostsAllowed(connectionString);
                        }
                        return MongoClients.create(buildClientSettings(connectionString));
                    })
                    .onErrorMap(
                            IllegalArgumentException.class,
                            error -> new AppsmithPluginException(
                                    AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR,
                                    MongoPluginErrorMessages.DS_CREATION_FAILED_ERROR_MSG,
                                    error.getMessage()))
                    .onErrorMap(e -> {
                        if (!(e instanceof AppsmithPluginException)) {
                            return new AppsmithPluginException(
                                    AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR,
                                    MongoPluginErrorMessages.DS_CREATION_FAILED_ERROR_MSG,
                                    e.getMessage());
                        }

                        return e;
                    })
                    .subscribeOn(scheduler);
        }

        /**
         * Client settings for a connection string: the plugin's pool settings, plus the policy-enforcing
         * {@link RestrictedHostInetAddressResolver} the driver consults for every server address, including servers
         * discovered through a {@code mongodb+srv} seed.
         */
        static MongoClientSettings buildClientSettings(ConnectionString connectionString) {
            return MongoClientSettings.builder()
                    .applyToConnectionPoolSettings(t -> t.applySettings(
                            ConnectionPoolSettings.builder().minSize(0).build()))
                    .applyConnectionString(connectionString)
                    .inetAddressResolver(new RestrictedHostInetAddressResolver())
                    .build();
        }

        /**
         * Create-time check of every host the datasource names, which also refuses the hosts of the platform's own
         * MongoDB. A configuration that names a destination from which the plugin can read no host is refused. A
         * configuration that names no host at all has nothing to judge and keeps its existing validation and driver
         * errors.
         */
        private static void assertHostsAllowed(DatasourceConfiguration datasourceConfiguration) {
            final List<String> hosts = hostsFromDatasourceConfiguration(datasourceConfiguration);
            if (hosts.isEmpty()) {
                if (namesAnyDestination(datasourceConfiguration)) {
                    throw new AppsmithPluginException(
                            AppsmithPluginError.PLUGIN_DATASOURCE_ARGUMENT_ERROR,
                            RestrictedHostFilter.HOST_NOT_ALLOWED);
                }
                return;
            }
            for (String host : hosts) {
                RestrictedHostFilter.assertHostAllowed(host, PlatformDatastore.MONGODB);
            }
        }

        /**
         * Create-time check of every host the driver read from the connection string it is about to use, so the
         * check covers the hosts the driver dials first. A host with no name resolves to the loopback address, so
         * that address is judged for it.
         */
        private static void assertHostsAllowed(ConnectionString connectionString) {
            for (String host : connectionString.getHosts()) {
                final String driverHost = new ServerAddress(host).getHost();
                RestrictedHostFilter.assertHostAllowed(
                        StringUtils.hasText(driverHost)
                                ? driverHost
                                : InetAddress.getLoopbackAddress().getHostAddress(),
                        PlatformDatastore.MONGODB);
            }
        }

        /** True when the configuration carries a connection string or at least one non-blank endpoint host. */
        private static boolean namesAnyDestination(DatasourceConfiguration datasourceConfiguration) {
            if (isUsingURI(datasourceConfiguration)) {
                return hasNonEmptyURI(datasourceConfiguration);
            }
            return datasourceConfiguration.getEndpoints() != null
                    && datasourceConfiguration.getEndpoints().stream()
                            .anyMatch(endpoint -> endpoint != null && StringUtils.hasText(endpoint.getHost()));
        }

        @Override
        public void datasourceDestroy(MongoClient mongoClient) {
            if (mongoClient != null) {
                mongoClient.close();
            }
        }

        @Override
        public Set<String> validateDatasource(DatasourceConfiguration datasourceConfiguration) {
            log.debug(Thread.currentThread().getName() + ": validateDatasource() called for Mongo plugin.");
            Set<String> invalids = new HashSet<>();
            List<Property> properties = datasourceConfiguration.getProperties();
            DBAuth authentication = (DBAuth) datasourceConfiguration.getAuthentication();
            if (isUsingURI(datasourceConfiguration)) {
                if (!hasNonEmptyURI(datasourceConfiguration)) {
                    invalids.add(MongoPluginErrorMessages.DS_EMPTY_CONNECTION_URI_ERROR_MSG);
                } else {
                    String mongoUri = (String) properties
                            .get(DATASOURCE_CONFIG_MONGO_URI_PROPERTY_INDEX)
                            .getValue();
                    if (!mongoUri.matches(MONGO_URI_REGEX)) {
                        invalids.add(MongoPluginErrorMessages.DS_INVALID_CONNECTION_STRING_URI_ERROR_MSG);
                    } else {
                        Map extractedInfo = extractInfoFromConnectionStringURI(mongoUri, MONGO_URI_REGEX);
                        if (extractedInfo == null) {
                            invalids.add(MongoPluginErrorMessages.DS_INVALID_CONNECTION_STRING_URI_ERROR_MSG);
                        } else {
                            if (extractedInfo.get(KEY_URI_DEFAULT_DBNAME) == null) {
                                invalids.add(MongoPluginErrorMessages.DS_MISSING_DEFAULT_DATABASE_NAME_ERROR_MSG);
                            }
                            if (!isAuthenticated(authentication, mongoUri)) {
                                String mongoUriWithHiddenPassword = buildURIFromExtractedInfo(extractedInfo, "****");
                                properties
                                        .get(DATASOURCE_CONFIG_MONGO_URI_PROPERTY_INDEX)
                                        .setValue(mongoUriWithHiddenPassword);
                                authentication = (authentication == null) ? new DBAuth() : authentication;
                                authentication.setUsername((String) extractedInfo.get(KEY_USERNAME));
                                authentication.setPassword((String) extractedInfo.get(KEY_PASSWORD));
                                authentication.setDatabaseName((String) extractedInfo.get(KEY_URI_DEFAULT_DBNAME));
                                datasourceConfiguration.setAuthentication(authentication);

                                // remove any default db set via form auto-fill via browser
                                if (datasourceConfiguration.getConnection() != null) {
                                    datasourceConfiguration.getConnection().setDefaultDatabaseName(null);
                                }
                            }
                        }
                    }
                }
            } else {
                List<Endpoint> endpoints = datasourceConfiguration.getEndpoints();
                if (CollectionUtils.isEmpty(endpoints)) {
                    invalids.add(MongoPluginErrorMessages.DS_MISSING_ENDPOINTS_ERROR_MSG);

                } else if (Connection.Type.REPLICA_SET.equals(
                        datasourceConfiguration.getConnection().getType())) {
                    if (endpoints.size() == 1 && endpoints.get(0).getPort() != null) {
                        invalids.add(MongoPluginErrorMessages.DS_NO_PORT_EXPECTED_IN_REPLICA_SET_CONNECTION_ERROR_MSG);
                    }
                }

                if (!CollectionUtils.isEmpty(endpoints)) {
                    boolean usingUri = endpoints.stream().anyMatch(endPoint -> isHostStringConnectionURI(endPoint));

                    if (usingUri) {
                        invalids.add(MongoPluginErrorMessages.DS_USING_URI_BUT_EXPECTED_FORM_FIELDS_ERROR_MSG);
                    }
                }

                if (authentication != null) {
                    DBAuth.Type authType = authentication.getAuthType();

                    if (authType == null || !VALID_AUTH_TYPES.contains(authType)) {
                        invalids.add(String.format(
                                MongoPluginErrorMessages.DS_INVALID_AUTH_TYPE_ERROR_MSG, VALID_AUTH_TYPES_STR));
                    }

                    if (!StringUtils.hasLength(authentication.getDatabaseName())) {
                        invalids.add(MongoPluginErrorMessages.DS_INVALID_AUTH_DATABASE_NAME);
                    }
                }

                /*
                 * Ideally, it is never expected to be null because the SSL dropdown is set to an initial value.
                 */
                if (datasourceConfiguration.getConnection() == null
                        || datasourceConfiguration.getConnection().getSsl() == null
                        || datasourceConfiguration.getConnection().getSsl().getAuthType() == null) {
                    invalids.add(MongoPluginErrorMessages.DS_SSL_CONFIGURATION_FETCHING_ERROR_MSG);
                }
            }

            return invalids;
        }

        @Override
        public Mono<DatasourceTestResult> testDatasource(DatasourceConfiguration datasourceConfiguration) {

            log.debug(Thread.currentThread().getName() + ": testDatasource() called for Mongo plugin.");
            Function<TimeoutException, Throwable> timeoutExceptionThrowableFunction =
                    error -> new AppsmithPluginException(
                            AppsmithPluginError.PLUGIN_DATASOURCE_TIMEOUT_ERROR,
                            MongoPluginErrorMessages.DS_TIMEOUT_ERROR_MSG);

            return datasourceCreate(datasourceConfiguration)
                    .flatMap(mongoClient -> {
                        log.debug(Thread.currentThread().getName() + ":Finding list of databases for Mongo plugin.");
                        final Publisher<String> result = mongoClient.listDatabaseNames();
                        final Mono<List<String>> documentMono =
                                Flux.from(result).collectList().cache();
                        return documentMono
                                .doFinally(ignored -> mongoClient.close())
                                .then(documentMono);
                    })
                    .flatMap(names -> {
                        final String defaultDatabaseName;
                        if (datasourceConfiguration.getConnection() != null) {
                            defaultDatabaseName =
                                    datasourceConfiguration.getConnection().getDefaultDatabaseName();
                        } else {
                            defaultDatabaseName = null;
                        }

                        final String authDatabaseName;
                        if (datasourceConfiguration.getAuthentication() != null
                                && !isBlank(((DBAuth) datasourceConfiguration.getAuthentication()).getDatabaseName())) {
                            authDatabaseName = ((DBAuth) datasourceConfiguration.getAuthentication()).getDatabaseName();
                        } else {
                            return Mono.just(
                                    new DatasourceTestResult(MongoPluginErrorMessages.DS_INVALID_AUTH_DATABASE_NAME));
                        }

                        final Optional<String> authDB = names.stream()
                                .filter(name -> name.equals(authDatabaseName))
                                .findFirst();

                        if (authDB.isEmpty()) {
                            return Mono.just(
                                    new DatasourceTestResult(MongoPluginErrorMessages.DS_INVALID_AUTH_DATABASE_NAME));
                        }

                        if (defaultDatabaseName == null || defaultDatabaseName.isBlank()) {
                            return Mono.just(new DatasourceTestResult());
                        }

                        final Optional<String> defaultDB = names.stream()
                                .filter(name -> name.equals(defaultDatabaseName))
                                .findFirst();

                        if (defaultDB.isEmpty()) {
                            // value entered in default database name is invalid
                            return Mono.just(new DatasourceTestResult(
                                    MongoPluginErrorMessages.DS_DEFAULT_DATABASE_NAME_INVALID_ERROR_MSG));
                        }
                        return Mono.just(new DatasourceTestResult());
                    })
                    .timeout(Duration.ofSeconds(TEST_DATASOURCE_TIMEOUT_SECONDS))
                    .onErrorMap(TimeoutException.class, timeoutExceptionThrowableFunction)
                    .onErrorResume(
                            error -> Mono.just(new DatasourceTestResult(mongoErrorUtils.getReadableError(error))))
                    .subscribeOn(scheduler);
        }

        @Override
        public Mono<DatasourceStructure> getStructure(
                MongoClient mongoClient, DatasourceConfiguration datasourceConfiguration, Boolean isMock) {
            log.debug(Thread.currentThread().getName() + ": getStructure() called for Mongo plugin.");
            final DatasourceStructure structure = new DatasourceStructure();
            List<DatasourceStructure.Table> tables = new ArrayList<>();
            structure.setTables(tables);

            final MongoDatabase database = mongoClient.getDatabase(getDatabaseName(datasourceConfiguration));

            return Flux.from(database.listCollectionNames())
                    .filter(collectionName -> {
                        if (isMock != null && isMock == true) {
                            return collectionName.equals(MOCK_DB_MOVIES_COLLECTION_NAME);
                        }
                        return true;
                    })
                    .sort((collectionName1, collectionName2) -> collectionName1.compareToIgnoreCase(collectionName2))
                    .flatMap(collectionName -> {
                        final ArrayList<DatasourceStructure.Column> columns = new ArrayList<>();
                        final ArrayList<DatasourceStructure.Template> templates = new ArrayList<>();
                        tables.add(new DatasourceStructure.Table(
                                DatasourceStructure.TableType.COLLECTION,
                                null,
                                collectionName,
                                columns,
                                new ArrayList<>(),
                                templates));

                        return Mono.zip(
                                Mono.just(columns),
                                Mono.just(templates),
                                Mono.just(collectionName),
                                Mono.from(database.getCollection(collectionName)
                                        .find()
                                        .limit(1)
                                        .first()));
                    })
                    .flatMap(tuple -> {
                        final ArrayList<DatasourceStructure.Column> columns = tuple.getT1();
                        final ArrayList<DatasourceStructure.Template> templates = tuple.getT2();
                        String collectionName = tuple.getT3();
                        Document document = tuple.getT4();

                        generateTemplatesAndStructureForACollection(collectionName, document, columns, templates);

                        return Mono.just(structure);
                    })
                    .collectList()
                    .thenReturn(structure)
                    /**
                     * This is to catch the cases when Mongo connection pool closes for some reason and hence throws
                     * IllegalStateException when query is run.
                     * Ref: https://github.com/appsmithorg/appsmith/issues/15548
                     */
                    .onErrorMap(IllegalStateException.class, error -> new StaleConnectionException(error.getMessage()))
                    // This is an experimental fix to handle the scenario where after a period of inactivity, the mongo
                    // database drops the connection which makes the client throw the following exception.
                    .onErrorMap(
                            MongoSocketWriteException.class, error -> new StaleConnectionException(error.getMessage()))
                    .onErrorMap(MongoCommandException.class, error -> {
                        if (MONGO_COMMAND_EXCEPTION_UNAUTHORIZED_ERROR_CODE.equals(error.getErrorCode())) {
                            return new AppsmithPluginException(
                                    AppsmithPluginError.PLUGIN_GET_STRUCTURE_ERROR,
                                    MongoPluginErrorMessages.DS_GET_STRUCTURE_ERROR_MSG);
                        }

                        return error;
                    })
                    .subscribeOn(scheduler);
        }

        @Override
        public Object substituteValueInInput(
                int index,
                String binding,
                String value,
                Object input,
                List<Map.Entry<String, String>> insertedParams,
                Object... args) {
            String jsonBody = (String) input;
            // The interface appends the matching Param as the last argument. When present, the first argument is
            // the `strictValues` flag passed by smartSubstituteBSON.
            Param param = (Param) args[args.length - 1];
            boolean strictValues = args.length > 1 && TRUE.equals(args[0]);
            DataType dataType = stringToKnownMongoDBDataTypeConverter(value, param.getClientDataType());
            if (strictValues) {
                if (DataType.BSON_SPECIAL_DATA_TYPES.equals(dataType)
                        && !value.trim().startsWith("\"")) {
                    // Strict values keeps a special data type literal that has no quotes around it as text.
                    dataType = DataType.STRING;
                }
                checkStrictValue(binding, value, dataType);
                // Skip sanitizeReplacement. It rewrites quoted special types, such as "ObjectId('...')", into raw
                // BSON, and strict values keep every string a string.
                return DataTypeStringUtils.jsonSmartReplacementPlaceholderWithValue(
                        jsonBody, value, dataType, insertedParams, null, param);
            }
            /*
             An array or object value that has a special data type member is written by this plugin, so that a
             member is turned into a special data type only when the complete member is one literal. A value with
             no client data type that is an array or object with such a member is written the same way. Every
             other value takes the common handling.
            */
            final boolean isArrayOrObject = DataType.ARRAY.equals(dataType) || DataType.JSON_OBJECT.equals(dataType);
            final boolean isUntypedArrayOrObject =
                    param.getClientDataType() == null && DataType.STRING.equals(dataType);
            if ((isArrayOrObject || isUntypedArrayOrObject) && isArrayOrObjectWithSpecialTypeMember(value)) {
                final DataType writtenDataType = isUntypedArrayOrObject ? DataType.BSON_SPECIAL_DATA_TYPES : dataType;
                insertedParams.add(new SimpleEntry<>(value, writtenDataType.toString()));
                return DataTypeStringUtils.placeholderPattern
                        .matcher(jsonBody)
                        .replaceFirst(Matcher.quoteReplacement(writeJsonWithSpecialTypeMembers(value)));
            }
            return DataTypeStringUtils.jsonSmartReplacementPlaceholderWithValue(
                    jsonBody, value, dataType, insertedParams, this, param);
        }

        /**
         * Reads `formData.strictValues.data`. Accepts a Boolean or a String, like smartSubstitution. Defaults to false.
         */
        private static boolean isStrictValues(Map<String, Object> formData) {
            Object strictValuesObject =
                    PluginUtils.getDataValueSafelyFromFormData(formData, STRICT_VALUES, OBJECT_TYPE, FALSE);
            if (strictValuesObject instanceof Boolean) {
                return (Boolean) strictValuesObject;
            }
            if (strictValuesObject instanceof String) {
                return Boolean.parseBoolean((String) strictValuesObject);
            }
            return false;
        }

        /**
         * Strict values: refuses a substituted value unless it is plain JSON data.
         *
         * <ul>
         *   <li>BSON and Mongo special types, such as ObjectId(...), are refused.
         *   <li>A JSON object or array is refused when any key, at any depth, starts with "$".
         *   <li>Strings, numbers, booleans, and null are allowed. They are written as JSON values.
         * </ul>
         *
         * The check walks the parsed value, parsed the same way as the substitution that follows, so it sees the
         * same keys that end up in the query.
         */
        static void checkStrictValue(String binding, String value, DataType dataType) {
            switch (dataType) {
                case BSON, BSON_SPECIAL_DATA_TYPES ->
                    throw new AppsmithPluginException(
                            AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                            String.format(MongoPluginErrorMessages.STRICT_VALUES_TYPE_NOT_ALLOWED_ERROR_MSG, binding));
                case JSON_OBJECT, ARRAY -> {
                    final Object parsed;
                    try {
                        parsed = new net.minidev.json.parser.JSONParser(
                                        net.minidev.json.parser.JSONParser.MODE_PERMISSIVE)
                                .parse(value);
                    } catch (net.minidev.json.parser.ParseException e) {
                        throw new AppsmithPluginException(
                                AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                                String.format(MongoPluginErrorMessages.STRICT_VALUES_UNPARSABLE_ERROR_MSG, binding));
                    }
                    if (hasKeyStartingWithDollar(parsed)) {
                        throw new AppsmithPluginException(
                                AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR,
                                String.format(
                                        MongoPluginErrorMessages.STRICT_VALUES_KEY_NOT_ALLOWED_ERROR_MSG, binding));
                    }
                }
                default -> {
                    // Other types are written as plain JSON values.
                }
            }
        }

        /**
         * Returns true when any map key in the parsed JSON tree starts with "$". Uses a work list instead of
         * recursion, so a deeply nested value cannot overflow the stack.
         */
        private static boolean hasKeyStartingWithDollar(Object root) {
            final Deque<Object> pending = new ArrayDeque<>();
            pending.push(root);
            while (!pending.isEmpty()) {
                final Object node = pending.pop();
                if (node instanceof Map<?, ?> map) {
                    for (Map.Entry<?, ?> entry : map.entrySet()) {
                        if (String.valueOf(entry.getKey()).startsWith("$")) {
                            return true;
                        }
                        if (entry.getValue() != null) {
                            pending.push(entry.getValue());
                        }
                    }
                } else if (node instanceof List<?> list) {
                    for (Object item : list) {
                        if (item != null) {
                            pending.push(item);
                        }
                    }
                }
            }
            return false;
        }

        /**
         * This method checks if the complete replacement string is one special Mongo data type literal like
         * `ObjectId(...)` or `ISODate(...)`. For complete list please check out `MongoSpecialDataTypes.java`. The
         * check for special data type only happens if the common data type detection logic identifies the data
         * type of the replacement value as `DataType.STRING`. A string that only contains a special data type
         * stays a string.
         *
         * @param replacement replacement value
         * @return identified data type of replacement value
         */
        private DataType stringToKnownMongoDBDataTypeConverter(String replacement, ClientDataType clientDataType) {
            AppsmithType appsmithType = DataTypeServiceUtils.getAppsmithType(
                    clientDataType, replacement, MongoSpecificDataTypes.pluginSpecificTypes);
            DataType dataType = appsmithType.type();
            if (dataType == DataType.STRING
                    && renderCompleteSpecialTypeLiteral(replacement).isPresent()) {
                dataType = DataType.BSON_SPECIAL_DATA_TYPES;
            }

            return dataType;
        }

        @Override
        public Mono<ActionExecutionResult> execute(
                MongoClient mongoClient,
                DatasourceConfiguration datasourceConfiguration,
                ActionConfiguration actionConfiguration) {
            // Unused function
            return Mono.error(
                    new AppsmithPluginException(MongoPluginError.QUERY_EXECUTION_FAILED, "Unsupported Operation"));
        }

        /**
         * This method coverts Mongo plugin's form data to Mongo's native query. Currently, it is meant to help users
         * switch easily from form based input to raw input mode by providing a readily available translation of the
         * form data to raw query.
         *
         * @return Mongo's native/raw query set at path `formData.formToNativeQuery.data`
         */
        @Override
        public void extractAndSetNativeQueryFromFormData(ActionConfiguration actionConfiguration) {
            log.debug(Thread.currentThread().getName()
                    + ": extractAndSetNativeQueryFromFormData() called for Mongo plugin.");
            Map<String, Object> formData = actionConfiguration.getFormData();
            if (formData != null && !formData.isEmpty()) {
                /* If it is not raw command, then it must be one of the mongo form commands */
                if (!isRawCommand(formData)) {

                    /*
                     This translation must happen only if the user has not edited the raw mode. Hence, check that
                     user has not provided any raw query.
                    */
                    if (isBlank(getDataValueSafelyFromFormData(formData, BODY, STRING_TYPE))) {
                        try {
                            String rawQuery = getRawQuery(actionConfiguration);
                            if (rawQuery != null) {
                                setValueSafelyInFormData(formData, NATIVE_QUERY_PATH_STATUS, SUCCESS);
                                setValueSafelyInFormData(formData, NATIVE_QUERY_PATH_DATA, rawQuery);
                            }
                        } catch (Exception e) {
                            throw new AppsmithPluginException(
                                    MongoPluginError.FORM_TO_NATIVE_TRANSLATION_ERROR, e.getMessage());
                        }
                    }
                }
            }
        }
    }

    private static Object cleanUp(Object object) {
        if (object instanceof JSONObject) {
            JSONObject jsonObject = (JSONObject) object;
            final boolean isSingleKey = jsonObject.keySet().size() == 1;

            if (isSingleKey && "$numberLong".equals(jsonObject.keys().next())) {
                return jsonObject.getBigInteger("$numberLong");

            } else if (isSingleKey && "$oid".equals(jsonObject.keys().next())) {
                return jsonObject.getString("$oid");

            } else if (isSingleKey && "$date".equals(jsonObject.keys().next())) {
                JSONObject dateJSON = jsonObject.optJSONObject("$date");
                /*
                    For dates before Jan 1, 1970 then the output json from MongoDB driver looks like
                    "$date": {
                        "$numberLong": "-493033770000"
                    }
                    And for dates on or after Jan 1, 1970 the output json from MongoDB driver is readily available and looks like
                    "$date": "2022-07-01T10:32:37.318Z"
                */
                if (dateJSON != null
                        && dateJSON.keySet().size() == 1
                        && "$numberLong".equals(dateJSON.keys().next())) {
                    return DateTimeFormatter.ISO_INSTANT.format(Instant.ofEpochMilli(dateJSON.getLong("$numberLong")));
                }
                return DateTimeFormatter.ISO_INSTANT.format(Instant.parse(jsonObject.getString("$date")));

            } else if (isSingleKey && "$numberDecimal".equals(jsonObject.keys().next())) {
                return new BigDecimal(jsonObject.getString("$numberDecimal"));

            } else {
                for (String key : new HashSet<>(jsonObject.keySet())) {
                    jsonObject.put(key, cleanUp(jsonObject.get(key)));
                }
            }

        } else if (object instanceof JSONArray) {
            Collection<Object> cleaned = new ArrayList<>();

            for (Object child : (JSONArray) object) {
                cleaned.add(cleanUp(child));
            }

            return new JSONArray(cleaned);
        }

        return object;
    }
}
