package com.appsmith.external.services;

import com.appsmith.external.constants.ConditionalOperator;
import com.appsmith.external.constants.DataType;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginError;
import com.appsmith.external.exceptions.pluginExceptions.AppsmithPluginException;
import com.appsmith.external.models.Condition;
import com.appsmith.external.models.UQIDataFilterParams;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static com.appsmith.external.helpers.PluginUtils.parseWhereClause;
import static com.appsmith.external.services.ce.FilterDataServiceCE.PAGINATE_LIMIT_KEY;
import static com.appsmith.external.services.ce.FilterDataServiceCE.PAGINATE_OFFSET_KEY;
import static com.appsmith.external.services.ce.FilterDataServiceCE.SORT_BY_COLUMN_NAME_KEY;
import static com.appsmith.external.services.ce.FilterDataServiceCE.SORT_BY_TYPE_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

public class FilterDataServiceTest {

    public static final String VALUE_DESCENDING = "Descending";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final FilterDataService filterDataService = FilterDataService.getInstance();

    @Test
    public void testGenerateTable() {
        Map<String, DataType> schema = Map.of(
                "id", DataType.INTEGER,
                "name", DataType.STRING,
                "status", DataType.BOOLEAN);

        String table = filterDataService.generateTable(schema);

        assertThat(table).isNotNull();
    }

    @Test
    public void testDropTable_rejectsSqlInjectionPayload() {
        AppsmithPluginException ex = assertThrows(AppsmithPluginException.class, () -> {
            filterDataService.dropTable("valid_table; DROP TABLE users; --");
        });
        assertThat(ex.getMessage()).contains("Invalid filter temporary table name");
    }

    @Test
    public void testDropTable_acceptsGeneratedTableName() {
        Map<String, DataType> schema = Map.of("id", DataType.INTEGER);
        String tableName = filterDataService.generateTable(schema);
        filterDataService.dropTable(tableName);
    }

    @Test
    public void generateLogicalOperatorTest() {

        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email id\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"i\",\n"
                + "        \"condition\": \"GTE\",\n"
                + "        \"value\": \"u\"\n"
                + "      },\n"
                + "      {\n"
                + "        \"condition\": \"AND\",\n"
                + "        \"children\": [\n"
                + "          {\n"
                + "            \"key\": \"d\",\n"
                + "            \"condition\": \"LTE\",\n"
                + "            \"value\": \"w\"\n"
                + "          },\n"
                + "          {\n"
                + "            \"condition\": \"AND\",\n"
                + "            \"children\": [\n"
                + "              {\n"
                + "                \"key\": \"a\",\n"
                + "                \"condition\": \"LTE\",\n"
                + "                \"value\": \"s\"\n"
                + "              }\n"
                + "            ]\n"
                + "          }\n"
                + "        ]\n"
                + "      },\n"
                + "      {\n"
                + "        \"condition\": \"AND\",\n"
                + "        \"children\": [\n"
                + "          {\n"
                + "            \"key\": \"u\",\n"
                + "            \"condition\": \"LTE\",\n"
                + "            \"value\": \"me\"\n"
                + "          }\n"
                + "        ]\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {

            ArrayNode items = (ArrayNode) objectMapper.readTree(data);
            Map<String, DataType> schema = filterDataService.generateSchema(items, null);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ConditionalOperator operator = condition.getOperator();
            List<Condition> conditions = (List<Condition>) condition.getValue();

            String expression =
                    filterDataService.generateLogicalExpression(conditions, new ArrayList<>(), schema, operator);
            assertThat(expression)
                    .isEqualTo(
                            " ( \"i\" >= ? )  and (  ( \"d\" <= ? )  and (  ( \"a\" <= ? )  )  )  and (  ( \"u\" <= ? )  ) ");

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testFilterSingleConditionWithWhereJson() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"15\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            assertEquals(filteredData.size(), 2);

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testFilterMultipleConditionsNew() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"anotherKey\": 20,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"anotherKey\": 12,\n"
                + "    \"orderStatus\": \"NOT READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"anotherKey\": 20,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"15\"\n"
                + "      },\n"
                + "      {\n"
                + "        \"key\": \"anotherKey\",\n"
                + "        \"condition\": \"GT\",\n"
                + "        \"value\": \"15\"\n"
                + "      },\n"
                + "      {\n"
                + "        \"key\": \"orderStatus\",\n"
                + "        \"condition\": \"EQ\",\n"
                + "        \"value\": \"READY\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            assertEquals(filteredData.size(), 1);

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testFilterInConditionForStringsNew() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"NOT READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"15\"\n"
                + "      },\n"
                + "      {\n"
                + "        \"key\": \"orderStatus\",\n"
                + "        \"condition\": \"IN\",\n"
                + "        \"value\": \"[\\\"READY\\\", \\\"NOT READY\\\"]\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            assertEquals(filteredData.size(), 2);

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testFilterInConditionForNumbersNew() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"NOT READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"15\"\n"
                + "      },\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"IN\",\n"
                + "        \"value\": \"[4.99, 19.99]\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            assertEquals(filteredData.size(), 1);

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testFilterNotInConditionForNumbersNew() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"NOT READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"15\"\n"
                + "      },\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"NOT_IN\",\n"
                + "        \"value\": \"[5.99, 19.00]\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            assertEquals(filteredData.size(), 2);

        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    @Test
    public void testMultiWordColumnNamesNew() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email id\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email id\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email id\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"15\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            assertEquals(filteredData.size(), 2);

            Iterator<String> fieldNamesIterator = filteredData.get(0).fieldNames();

            List<String> columnNames = Stream.generate(() -> null)
                    .takeWhile(x -> fieldNamesIterator.hasNext())
                    .map(n -> fieldNamesIterator.next())
                    .collect(Collectors.toList());

            assertThat(columnNames)
                    .containsExactlyInAnyOrder(
                            "id", "email id", "userName", "productName", "orderAmount", "orderStatus");

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testEmptyValuesInSomeColumnsNew() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email id\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"15\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            assertEquals(filteredData.size(), 2);

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testValuesOfUnsupportedDataTypeNew() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email id\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"date\": \"2021-09-01\",\n"
                + "    \"datetime\": \"2021-09-01T00:01:00.000Z\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"date\": \"2021-09-01\",\n"
                + "    \"datetime\": \"2021-09-01T00:01:00.000Z\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"date\": \"2021-09-01\",\n"
                + "    \"datetime\": \"2021-09-01T00:01:00.000Z\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"15\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            assertEquals(filteredData.size(), 2);

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testConditionTypeMismatch() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email id\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"String here where number is expected\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            // Since the data type expected for orderAmount is float, but the value given is String, assert exception
            assertThrows(
                    AppsmithPluginException.class,
                    () -> filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null)));

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testEmptyConditions() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email id\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": \"USD 4.99\",\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  }\n"
                + "]";

        String whereJson =
                "{\n" + "  \"where\": {\n" + "    \"children\": [],\n" + "    \"condition\": \"AND\"\n" + "  }\n" + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData = filterDataService.filterDataNew(
                    items, new UQIDataFilterParams(condition, null, null, null), new HashMap<>());

            assertEquals(3, filteredData.size());
            assertEquals("USD 4.99", filteredData.get(0).get("orderAmount").asText());
            assertEquals("9.99", filteredData.get(1).get("orderAmount").asText());

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testConditionNullValueMatch() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email id\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"EQ\",\n"
                + "        \"value\": \"null\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            // Since there are no null orderAmounts, the filtered data would be empty.
            assertEquals(filteredData.size(), 0);

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testDateCondition() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email id\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"date\": \"2021-09-01\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"date\": \"2021-09-02\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"date\": \"2021-09-03\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"date\",\n"
                + "        \"condition\": \"GTE\",\n"
                + "        \"value\": \"2021-09-02\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            assertEquals(filteredData.size(), 2);

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testFilterDataNew_withTimestampClause_returnsCorrectValues() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email id\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"date\": \"2021-09-01 00:01:00\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"date\": \"2021-09-02 00:02:00\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": \"\",\n"
                + "    \"email id\": \"\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"date\": \"2021-09-03 00:03:00\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"date\",\n"
                + "        \"condition\": \"GTE\",\n"
                + "        \"value\": \"2021-09-02 00:02:00\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            assertEquals(filteredData.size(), 2);

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testProjection() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"15\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData = filterDataService.filterDataNew(
                    items, new UQIDataFilterParams(condition, List.of("id", "email"), null, null));

            assertEquals(filteredData.size(), 2);

            List<String> expectedColumns = List.of("id", "email");
            List<String> returnedColumns = new ArrayList<>();
            filteredData.get(0).fieldNames().forEachRemaining(columnName -> returnedColumns.add(columnName));
            assertEquals(expectedColumns, returnedColumns);
        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testSortBy() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"15\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            List<Map<String, String>> sortBy = new ArrayList<>();
            Map<String, String> sortCondition1 = new HashMap<>();
            sortCondition1.put(SORT_BY_COLUMN_NAME_KEY, "orderAmount");
            sortCondition1.put(SORT_BY_TYPE_KEY, VALUE_DESCENDING);
            sortBy.add(sortCondition1);
            Map<String, String> sortCondition2 = new HashMap<>();
            sortCondition2.put(SORT_BY_COLUMN_NAME_KEY, ""); // column name empty
            sortCondition2.put(SORT_BY_TYPE_KEY, VALUE_DESCENDING);
            sortBy.add(sortCondition2);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, sortBy, null));

            assertEquals(filteredData.size(), 2);

            List<String> expectedOrder = List.of("9.99", "4.99");
            List<String> returnedOrder = new ArrayList<>();
            returnedOrder.add(filteredData.get(0).get("orderAmount").asText());
            returnedOrder.add(filteredData.get(1).get("orderAmount").asText());
            assertEquals(expectedOrder, returnedOrder);
        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testPagination() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"25\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            HashMap<String, String> paginateBy = new HashMap<>();
            paginateBy.put(PAGINATE_LIMIT_KEY, "2");
            paginateBy.put(PAGINATE_OFFSET_KEY, "1");

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, paginateBy));

            assertEquals(filteredData.size(), 2);

            List<String> expectedOrderAmountValues = List.of("9.99", "19.99");
            List<String> returnedOrderAmountValues = new ArrayList<>();
            returnedOrderAmountValues.add(filteredData.get(0).get("orderAmount").asText());
            returnedOrderAmountValues.add(filteredData.get(1).get("orderAmount").asText());
            assertEquals(expectedOrderAmountValues, returnedOrderAmountValues);
        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testProjectionSortingAndPaginationTogether() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"20\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            List<String> projectColumns = List.of("id", "email", "orderAmount");

            List<Map<String, String>> sortBy = new ArrayList<>();
            Map<String, String> sortCondition = new HashMap<>();
            sortCondition.put(SORT_BY_COLUMN_NAME_KEY, "orderAmount");
            sortCondition.put(SORT_BY_TYPE_KEY, VALUE_DESCENDING);
            sortBy.add(sortCondition);

            HashMap<String, String> paginateBy = new HashMap<>();
            paginateBy.put(PAGINATE_LIMIT_KEY, "1");
            paginateBy.put(PAGINATE_OFFSET_KEY, "1");

            ArrayNode filteredData = filterDataService.filterDataNew(
                    items, new UQIDataFilterParams(condition, projectColumns, sortBy, paginateBy));

            assertEquals(filteredData.size(), 1);

            String expectedOrderAmount = "9.99";
            String returnedOrderAmount = filteredData.get(0).get("orderAmount").asText();
            assertEquals(expectedOrderAmount, returnedOrderAmount);
        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testSortByWithEmptyColumnNameOnly() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"Tuna Salad\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"Beef steak\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderAmount\",\n"
                + "        \"condition\": \"LT\",\n"
                + "        \"value\": \"15\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            List<Map<String, String>> sortBy = new ArrayList<>();
            Map<String, String> sortCondition1 = new HashMap<>();
            sortCondition1.put(SORT_BY_COLUMN_NAME_KEY, "");
            sortCondition1.put(SORT_BY_TYPE_KEY, VALUE_DESCENDING);
            sortBy.add(sortCondition1);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, sortBy, null));

            assertEquals(filteredData.size(), 2);

            List<String> expectedOrder = List.of("4.99", "9.99");
            List<String> returnedOrder = new ArrayList<>();
            returnedOrder.add(filteredData.get(0).get("orderAmount").asText());
            returnedOrder.add(filteredData.get(1).get("orderAmount").asText());
            assertEquals(expectedOrder, returnedOrder);
        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    @Test
    public void testFilterEmptyAndNonEmptyCondition() {
        String data = "[\n" + "  {\n"
                + "    \"id\": 2381224,\n"
                + "    \"email\": \"michael.lawson@reqres.in\",\n"
                + "    \"userName\": \"Michael Lawson\",\n"
                + "    \"productName\": \"Chicken Sandwich\",\n"
                + "    \"orderAmount\": 4.99,\n"
                + "    \"orderStatus\": \"READY\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 2736212,\n"
                + "    \"email\": \"lindsay.ferguson@reqres.in\",\n"
                + "    \"userName\": \"Lindsay Ferguson\",\n"
                + "    \"productName\": \"\",\n"
                + "    \"orderAmount\": 9.99,\n"
                + "    \"orderStatus\": \"\"\n"
                + "  },\n"
                + "  {\n"
                + "    \"id\": 6788734,\n"
                + "    \"email\": \"tobias.funke@reqres.in\",\n"
                + "    \"userName\": \"Tobias Funke\",\n"
                + "    \"productName\": \"\",\n"
                + "    \"orderAmount\": 19.99,\n"
                + "    \"orderStatus\": \"NOT READY\"\n"
                + "  }\n"
                + "]";

        String whereJson = "{\n" + "  \"where\": {\n"
                + "    \"children\": [\n"
                + "      {\n"
                + "        \"key\": \"orderStatus\",\n"
                + "        \"condition\": \"EQ\",\n"
                + "        \"value\": \"\"\n"
                + "      },\n"
                + "      {\n"
                + "        \"key\": \"productName\",\n"
                + "        \"condition\": \"EQ\"\n"
                + "      }\n"
                + "    ],\n"
                + "    \"condition\": \"AND\"\n"
                + "  }\n"
                + "}";

        try {
            ArrayNode items = (ArrayNode) objectMapper.readTree(data);

            Map<String, Object> whereClause = objectMapper.readValue(whereJson, HashMap.class);
            Map<String, Object> unparsedWhereClause = (Map<String, Object>) whereClause.get("where");
            Condition condition = parseWhereClause(unparsedWhereClause);

            ArrayNode filteredData =
                    filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

            assertEquals(filteredData.size(), 1);

        } catch (IOException e) {
            e.printStackTrace();
            fail(e.getMessage());
        }
    }

    private static final String SIMPLE_DATA = "[\n" + "  {\n"
            + "    \"id\": 1,\n"
            + "    \"email\": \"user@example.com\",\n"
            + "    \"name\": \"Alice\"\n"
            + "  },\n"
            + "  {\n"
            + "    \"id\": 2,\n"
            + "    \"email\": \"admin@example.com\",\n"
            + "    \"name\": \"Bob\"\n"
            + "  }\n"
            + "]";

    @Test
    public void testProjectionWithInvalidColumnName_throwsException() throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);
        List<String> projectionColumns = List.of("id", "nonExistentColumn");

        AppsmithPluginException exception = assertThrows(AppsmithPluginException.class, () -> {
            filterDataService.filterDataNew(items, new UQIDataFilterParams(null, projectionColumns, null, null));
        });
        assertThat(exception.getMessage()).contains("nonExistentColumn");
        assertThat(exception.getMessage()).contains("not found in the known column names");
    }

    @Test
    public void testSortByWithInvalidColumnName_throwsException() throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);
        List<Map<String, String>> sortBy =
                List.of(Map.of(SORT_BY_COLUMN_NAME_KEY, "nonExistentColumn", SORT_BY_TYPE_KEY, VALUE_DESCENDING));

        AppsmithPluginException exception = assertThrows(AppsmithPluginException.class, () -> {
            filterDataService.filterDataNew(items, new UQIDataFilterParams(null, null, sortBy, null));
        });
        assertThat(exception.getMessage()).contains("nonExistentColumn");
        assertThat(exception.getMessage()).contains("not found in the known column names");
    }

    @Test
    public void testProjectionWithBacktickInjection_throwsException() throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);
        List<String> maliciousProjection = List.of("id` , FILE_READ('/etc/passwd') AS leaked , `id");

        AppsmithPluginException exception = assertThrows(AppsmithPluginException.class, () -> {
            filterDataService.filterDataNew(items, new UQIDataFilterParams(null, maliciousProjection, null, null));
        });
        assertThat(exception.getMessage()).contains("not found in the known column names");
    }

    @Test
    public void testSortByWithBacktickInjection_throwsException() throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);
        List<Map<String, String>> maliciousSortBy = List.of(Map.of(
                SORT_BY_COLUMN_NAME_KEY,
                "id` , FILE_READ('/etc/passwd') AS leaked , `id",
                SORT_BY_TYPE_KEY,
                VALUE_DESCENDING));

        AppsmithPluginException exception = assertThrows(AppsmithPluginException.class, () -> {
            filterDataService.filterDataNew(items, new UQIDataFilterParams(null, null, maliciousSortBy, null));
        });
        assertThat(exception.getMessage()).contains("not found in the known column names");
    }

    @Test
    public void testSchemaRejectsBackticksInColumnNames() {
        String dataWithBacktickColumn =
                "[\n" + "  {\n" + "    \"normal_col\": \"value1\",\n" + "    \"bad`col\": \"value2\"\n" + "  }\n" + "]";

        AppsmithPluginException exception = assertThrows(AppsmithPluginException.class, () -> {
            ArrayNode items = (ArrayNode) objectMapper.readTree(dataWithBacktickColumn);
            filterDataService.filterDataNew(items, new UQIDataFilterParams(null, null, null, null));
        });
        assertThat(exception.getMessage()).contains("unsupported symbols in column names");
    }

    @Test
    public void testProjectionWithSqlExpressionInjection_throwsException() throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);
        List<String> maliciousProjection = List.of("(SELECT CURRENT_TIMESTAMP)");

        AppsmithPluginException exception = assertThrows(AppsmithPluginException.class, () -> {
            filterDataService.filterDataNew(items, new UQIDataFilterParams(null, maliciousProjection, null, null));
        });
        assertThat(exception.getMessage()).contains("not found in the known column names");
    }

    @Test
    public void testValidProjectionStillWorks() throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);
        List<String> projectionColumns = List.of("id", "email");

        ArrayNode result =
                filterDataService.filterDataNew(items, new UQIDataFilterParams(null, projectionColumns, null, null));

        assertEquals(2, result.size());
        List<String> returnedColumns = new ArrayList<>();
        result.get(0).fieldNames().forEachRemaining(returnedColumns::add);
        assertEquals(List.of("id", "email"), returnedColumns);
    }

    @Test
    public void testValidSortByStillWorks() throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);
        List<Map<String, String>> sortBy =
                List.of(Map.of(SORT_BY_COLUMN_NAME_KEY, "id", SORT_BY_TYPE_KEY, VALUE_DESCENDING));

        ArrayNode result = filterDataService.filterDataNew(items, new UQIDataFilterParams(null, null, sortBy, null));

        assertEquals(2, result.size());
        assertEquals(2, result.get(0).get("id").asInt());
        assertEquals(1, result.get(1).get("id").asInt());
    }

    @Test
    public void testSortByWithNullOrder_throwsException() throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);
        Map<String, String> sortCondition = new HashMap<>();
        sortCondition.put(SORT_BY_COLUMN_NAME_KEY, "id");
        sortCondition.put(SORT_BY_TYPE_KEY, null);
        List<Map<String, String>> sortBy = List.of(sortCondition);

        AppsmithPluginException exception = assertThrows(AppsmithPluginException.class, () -> {
            filterDataService.filterDataNew(items, new UQIDataFilterParams(null, null, sortBy, null));
        });
        assertThat(exception.getMessage()).contains("Sort order is required for column");
    }

    @Test
    public void testSortByWithInvalidOrder_throwsException() throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);
        List<Map<String, String>> sortBy =
                List.of(Map.of(SORT_BY_COLUMN_NAME_KEY, "id", SORT_BY_TYPE_KEY, "INVALID_ORDER"));

        AppsmithPluginException exception = assertThrows(AppsmithPluginException.class, () -> {
            filterDataService.filterDataNew(items, new UQIDataFilterParams(null, null, sortBy, null));
        });
        assertThat(exception.getMessage()).contains("Unsupported sort order");
    }

    @Test
    public void testInvalidProjectionDoesNotLeakTable() throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);
        List<String> badProjection = List.of("nonExistentColumn");

        assertThrows(AppsmithPluginException.class, () -> {
            filterDataService.filterDataNew(items, new UQIDataFilterParams(null, badProjection, null, null));
        });

        ArrayNode result =
                filterDataService.filterDataNew(items, new UQIDataFilterParams(null, List.of("id"), null, null));
        assertEquals(2, result.size());
    }

    private Condition whereClause(Map<String, Object>... children) {
        return parseWhereClause(Map.of("condition", "AND", "children", List.of(children)));
    }

    private void assertUnknownColumnRejected(Condition condition, String columnName) throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);

        AppsmithPluginException exception = assertThrows(
                AppsmithPluginException.class,
                () -> filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null)));

        assertEquals(AppsmithPluginError.PLUGIN_EXECUTE_ARGUMENT_ERROR, exception.getError());
        assertThat(exception.getMessage()).startsWith(columnName + " not found in the known column names");
    }

    @Test
    public void testWhereWithUnknownColumn_throwsException() throws IOException {
        Condition condition = whereClause(Map.of("condition", "EQ", "key", "unknownColumn", "value", "1"));

        assertUnknownColumnRejected(condition, "unknownColumn");
    }

    @Test
    public void testWhereWithUnknownColumnInNestedGroup_throwsException() throws IOException {
        Condition condition = whereClause(
                Map.of("condition", "EQ", "key", "id", "value", "1"),
                Map.of(
                        "condition",
                        "OR",
                        "children",
                        List.of(Map.of("condition", "EQ", "key", "unknownColumn", "value", ""))));

        assertUnknownColumnRejected(condition, "unknownColumn");
    }

    @Test
    public void testWhereWithColumnNameContainingQuote_throwsException() throws IOException {
        Condition condition = whereClause(Map.of("condition", "EQ", "key", "na\"me", "value", ""));

        assertUnknownColumnRejected(condition, "na\"me");
    }

    @Test
    public void testWhereWithKnownColumn_filtersRows() throws IOException {
        ArrayNode items = (ArrayNode) objectMapper.readTree(SIMPLE_DATA);
        Condition condition = whereClause(Map.of("condition", "EQ", "key", "id", "value", "1"));

        ArrayNode result = filterDataService.filterDataNew(items, new UQIDataFilterParams(condition, null, null, null));

        assertEquals(1, result.size());
        assertEquals(1, result.get(0).get("id").asInt());
    }

    @Test
    public void testGenerateLogicalExpression_quotesColumnNameContainingQuote() {
        Map<String, DataType> schema = Map.of("na\"me", DataType.STRING);
        Condition condition = whereClause(Map.of("condition", "EQ", "key", "na\"me", "value", "Alice"));

        String expression = filterDataService.generateLogicalExpression(
                (List<Condition>) condition.getValue(), new ArrayList<>(), schema, condition.getOperator());

        assertThat(expression).isEqualTo(" ( \"na\"\"me\" = ? ) ");
    }

    private static final Map<DataType, DataType> NUMERIC_AS_DOUBLE = Map.of(
            DataType.INTEGER, DataType.DOUBLE,
            DataType.LONG, DataType.DOUBLE,
            DataType.FLOAT, DataType.DOUBLE);

    private ArrayNode mixedNumericAlphanumericItems() throws IOException {
        String data = "["
                + "{\"code\": \"101\", \"note\": \"\", \"amount\": \"10\"},"
                + "{\"code\": \"A102\", \"note\": \"42\", \"amount\": \"20.5\"},"
                + "{\"code\": \"103B\", \"note\": \"B7\", \"amount\": \"30\"},"
                + "{\"code\": \"\", \"note\": \"\", \"amount\": \"\"}"
                + "]";
        return (ArrayNode) objectMapper.readTree(data);
    }

    @Test
    void should_preserveAlphanumericAndArrayValues_when_columnHasNumericFirstRow() throws IOException {
        // Given
        String data = "["
                + "{\"code\": \"101\", \"note\": \"\", \"tags\": \"100\"},"
                + "{\"code\": \"A102\", \"note\": \"42\", \"tags\": \"[1,2]\"},"
                + "{\"code\": \"103B\", \"note\": \"B7\", \"tags\": \"200\"},"
                + "{\"code\": \"\", \"note\": \"\", \"tags\": \"\"}"
                + "]";
        ArrayNode items = (ArrayNode) objectMapper.readTree(data);

        // When
        ArrayNode allRows = filterDataService.filterDataNew(
                items, new UQIDataFilterParams(new Condition(), null, null, null), NUMERIC_AS_DOUBLE);

        // Then
        assertThat(allRows).hasSize(4);
        assertThat(allRows.get(0).get("code").asText()).isEqualTo("101");
        assertThat(allRows.get(1).get("code").asText()).isEqualTo("A102");
        assertThat(allRows.get(2).get("code").asText()).isEqualTo("103B");
        assertThat(allRows.get(3).get("code").asText()).isEmpty();
        assertThat(allRows.get(2).get("note").asText()).isEqualTo("B7");
        assertThat(allRows.get(1).get("tags").asText()).isEqualTo("[1,2]");
    }

    @Test
    void should_matchAlphanumericRow_when_equalityFilterTargetsMixedColumn() throws IOException {
        // Given
        ArrayNode items = mixedNumericAlphanumericItems();
        Condition eqAlpha = whereClause(Map.of("condition", "EQ", "key", "code", "value", "A102"));

        // When
        ArrayNode matched = filterDataService.filterDataNew(
                items, new UQIDataFilterParams(eqAlpha, null, null, null), NUMERIC_AS_DOUBLE);

        // Then
        assertThat(matched).hasSize(1);
        assertThat(matched.get(0).get("code").asText()).isEqualTo("A102");
    }

    @Test
    void should_preserveNumericComparison_when_allColumnValuesAreNumeric() throws IOException {
        // Given
        ArrayNode items = mixedNumericAlphanumericItems();
        Condition gtFifteen = whereClause(Map.of("condition", "GT", "key", "amount", "value", "15"));

        // When
        ArrayNode numericFiltered = filterDataService.filterDataNew(
                items, new UQIDataFilterParams(gtFifteen, null, null, null), NUMERIC_AS_DOUBLE);

        // Then
        assertThat(numericFiltered).hasSize(2);
    }

    @Test
    void should_preserveObjectAndBsonValues_when_columnWidensToString() throws IOException {
        // Given
        String data = "["
                + "{\"payload\": \"{\\\"a\\\":1}\", \"bsonCol\": \"{a: 1}\"},"
                + "{\"payload\": \"123\", \"bsonCol\": \"456\"}"
                + "]";
        ArrayNode items = (ArrayNode) objectMapper.readTree(data);

        // When
        ArrayNode allRows = filterDataService.filterDataNew(
                items, new UQIDataFilterParams(new Condition(), null, null, null), NUMERIC_AS_DOUBLE);

        // Then
        assertThat(allRows).hasSize(2);
        assertThat(allRows.get(0).get("payload").asText()).isEqualTo("{\"a\":1}");
        assertThat(allRows.get(1).get("payload").asText()).isEqualTo("123");
        assertThat(allRows.get(0).get("bsonCol").asText()).isEqualTo("{a: 1}");
        assertThat(allRows.get(1).get("bsonCol").asText()).isEqualTo("456");
    }
}
