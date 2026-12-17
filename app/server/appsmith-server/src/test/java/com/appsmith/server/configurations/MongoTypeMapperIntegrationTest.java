package com.appsmith.server.configurations;

import com.appsmith.server.domains.Layout;
import com.appsmith.server.domains.NewPage;
import org.apache.commons.lang3.mutable.MutableInt;
import org.bson.Document;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.ReactiveMongoTemplate;
import org.springframework.data.mongodb.core.convert.DefaultMongoTypeMapper;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Reads a stored page through both Mongo templates of the application. A type key in the stored page selects a class
 * only when the class is a type that Appsmith persists.
 */
@SpringBootTest
@DisplayName("GHSA-4px3-4h35-rxqg: template reads of stored type keys")
class MongoTypeMapperIntegrationTest {

    @Autowired
    MongoTemplate mongoTemplate;

    @Autowired
    ReactiveMongoTemplate reactiveMongoTemplate;

    private final String pageId = "mongo-type-mapper-" + UUID.randomUUID();

    @AfterEach
    void cleanup() {
        mongoTemplate
                .getCollection(mongoTemplate.getCollectionName(NewPage.class))
                .deleteOne(new Document("_id", pageId));
    }

    @Test
    void should_readPlainMap_when_blockingTemplateReadsStoredPage() {
        // Given
        insertPageWithForeignTypeInDsl();

        // When
        NewPage newPage = mongoTemplate.findById(pageId, NewPage.class);

        // Then
        assertThat(newPage).isNotNull();
        assertPlainDsl(newPage);
    }

    @Test
    void should_readPlainMap_when_reactiveTemplateReadsStoredPage() {
        // Given
        insertPageWithForeignTypeInDsl();

        // When
        Mono<NewPage> newPage = reactiveMongoTemplate.findById(pageId, NewPage.class);

        // Then
        StepVerifier.create(newPage)
                .assertNext(MongoTypeMapperIntegrationTest::assertPlainDsl)
                .verifyComplete();
    }

    private void insertPageWithForeignTypeInDsl() {
        Document typedValue =
                new Document(DefaultMongoTypeMapper.DEFAULT_TYPE_KEY, MutableInt.class.getName()).append("value", 7);
        Document dsl = new Document("widgetName", "MainContainer").append("style", typedValue);
        Document page = new Document("_id", pageId)
                .append("applicationId", "application-id")
                .append(
                        "unpublishedPage",
                        new Document("name", "Page1").append("layouts", List.of(new Document("dsl", dsl))));
        mongoTemplate
                .getCollection(mongoTemplate.getCollectionName(NewPage.class))
                .insertOne(page);
    }

    private static void assertPlainDsl(NewPage newPage) {
        Layout layout = newPage.getUnpublishedPage().getLayouts().get(0);
        assertThat(layout.getDsl()).containsEntry("widgetName", "MainContainer");
        assertThat(layout.getDsl().get("style")).isInstanceOf(Map.class);
    }
}
