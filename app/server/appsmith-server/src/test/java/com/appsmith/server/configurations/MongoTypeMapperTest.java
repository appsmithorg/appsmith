package com.appsmith.server.configurations;

import com.appsmith.external.constants.Authentication;
import com.appsmith.external.models.BaseDomain;
import com.appsmith.external.models.DBAuth;
import com.appsmith.external.models.DatasourceConfiguration;
import com.appsmith.server.domains.Layout;
import com.appsmith.server.domains.NewPage;
import com.appsmith.server.domains.Theme;
import org.apache.commons.lang3.mutable.MutableInt;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.convert.DefaultMongoTypeMapper;
import org.springframework.data.mongodb.core.convert.MappingMongoConverter;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reads stored documents through the converter that {@link MongoConfig} builds. A type key in a stored document
 * selects a class only when the class is a type that Appsmith persists.
 */
@DisplayName("GHSA-4px3-4h35-rxqg: converter reads of stored type keys")
class MongoTypeMapperTest {

    private static final String TYPE_KEY = DefaultMongoTypeMapper.DEFAULT_TYPE_KEY;

    private MappingMongoConverter converter;

    /** A class outside the packages that hold persisted types. */
    static class UnlistedType {
        String label;
    }

    @BeforeEach
    void setUp() {
        MongoConfig mongoConfig = new MongoConfig();
        converter = mongoConfig.mappingMongoConverter(mongoConfig.typeMapper(), new MongoMappingContext());
        converter.afterPropertiesSet();
    }

    @Test
    void should_readPlainMap_when_untypedMapHoldsForeignType() {
        // Given
        Document typedValue = new Document(TYPE_KEY, MutableInt.class.getName()).append("value", 7);
        Document typedChild = new Document(TYPE_KEY, MutableInt.class.getName()).append("value", 9);
        Document dsl = new Document("widgetName", "MainContainer")
                .append("style", typedValue)
                .append("children", List.of(typedChild));
        Document layout = new Document("dsl", dsl).append("widgetNames", List.of("MainContainer"));
        Document page = new Document("_id", "page-id")
                .append("applicationId", "application-id")
                .append("unpublishedPage", new Document("name", "Page1").append("layouts", List.of(layout)));

        // When
        NewPage newPage = converter.read(NewPage.class, page);

        // Then
        Layout readLayout = newPage.getUnpublishedPage().getLayouts().get(0);
        assertThat(readLayout.getWidgetNames()).containsExactly("MainContainer");
        assertThat(readLayout.getDsl()).containsEntry("widgetName", "MainContainer");
        assertThat(readLayout.getDsl().get("style")).isInstanceOf(Map.class);
        assertThat(readLayout.getDsl().get("children")).asList().singleElement().isInstanceOf(Map.class);
    }

    @Test
    void should_readPlainMap_when_untypedFieldHoldsUnlistedAppsmithType() {
        // Given
        Document typedValue = new Document(TYPE_KEY, UnlistedType.class.getName()).append("label", "primary");
        Document theme = new Document("_id", "theme-id")
                .append("name", "custom")
                .append("properties", new Document("colors", typedValue));

        // When
        Theme readTheme = converter.read(Theme.class, theme);

        // Then
        assertThat(readTheme.getName()).isEqualTo("custom");
        assertThat(readTheme.getProperties()).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) readTheme.getProperties()).get("colors")).isInstanceOf(Map.class);
    }

    @Test
    void should_restoreAuthenticationSubtype_when_aliasIsStored() {
        // Given
        Document authentication = new Document(TYPE_KEY, Authentication.DB_AUTH)
                .append("username", "reader")
                .append("databaseName", "inventory");
        Document datasourceConfiguration = new Document("authentication", authentication);

        // When
        DatasourceConfiguration readConfiguration =
                converter.read(DatasourceConfiguration.class, datasourceConfiguration);

        // Then
        assertThat(readConfiguration.getAuthentication()).isInstanceOf(DBAuth.class);
        DBAuth dbAuth = (DBAuth) readConfiguration.getAuthentication();
        assertThat(dbAuth.getUsername()).isEqualTo("reader");
        assertThat(dbAuth.getDatabaseName()).isEqualTo("inventory");
    }

    @Test
    void should_roundTripDomain_when_typeIsPersisted() {
        // Given
        Theme theme = new Theme();
        theme.setName("custom");
        theme.setDisplayName("Custom");
        theme.setProperties(Map.of("colors", Map.of("primaryColor", "#553DE9")));
        Document stored = new Document();

        // When
        converter.write(theme, stored);
        BaseDomain readDomain = converter.read(BaseDomain.class, stored);

        // Then
        assertThat(stored.get(TYPE_KEY)).isEqualTo(Theme.class.getName());
        assertThat(readDomain).isInstanceOf(Theme.class);
        Theme readTheme = (Theme) readDomain;
        assertThat(readTheme.getName()).isEqualTo("custom");
        assertThat(readTheme.getDisplayName()).isEqualTo("Custom");
        assertThat(readTheme.getProperties()).isEqualTo(Map.of("colors", Map.of("primaryColor", "#553DE9")));
    }
}
