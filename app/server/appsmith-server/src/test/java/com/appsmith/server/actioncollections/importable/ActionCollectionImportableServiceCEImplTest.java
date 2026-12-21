package com.appsmith.server.actioncollections.importable;

import com.appsmith.server.actioncollections.base.ActionCollectionService;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.domains.ActionCollection;
import com.appsmith.server.domains.Application;
import com.appsmith.server.dtos.ActionCollectionDTO;
import com.appsmith.server.dtos.ApplicationJson;
import com.appsmith.server.dtos.ImportActionCollectionResultDTO;
import com.appsmith.server.dtos.ImportingMetaDTO;
import com.appsmith.server.dtos.MappedImportableResourcesDTO;
import com.appsmith.server.imports.importable.artifactbased.ArtifactBasedImportableService;
import com.appsmith.server.repositories.ActionCollectionRepository;
import com.appsmith.server.testhelpers.LockProbeCallbackThread;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ActionCollectionImportableServiceCEImplTest {

    private static final String PAGE_ID = "page-id";
    private static final String FILE_ID_A = "Page1_JSObject1";
    private static final String FILE_ID_B = "Page1_JSObject2";
    private static final String SAVED_ID_A = "saved-collection-a";
    private static final String SAVED_ID_B = "saved-collection-b";

    @Mock
    private ActionCollectionService actionCollectionService;

    @Mock
    private ActionCollectionRepository actionCollectionRepository;

    @Mock
    private ArtifactBasedImportableService<ActionCollection, Application> applicationImportableService;

    @InjectMocks
    private ActionCollectionImportableServiceCEImpl actionCollectionImportableService;

    private LockProbeCallbackThread callbackThread;

    @BeforeEach
    void setUp() {
        callbackThread = new LockProbeCallbackThread();
    }

    @AfterEach
    void tearDown() {
        callbackThread.close();
    }

    static Stream<Arguments> collectionResults() {
        return Stream.of(
                collectionResult(
                        "savedActionCollectionIds", ImportActionCollectionResultDTO::getSavedActionCollectionIds),
                collectionResult(
                        "savedActionCollectionMap", ImportActionCollectionResultDTO::getSavedActionCollectionMap));
    }

    private static Arguments collectionResult(
            String name, Function<ImportActionCollectionResultDTO, Object> sharedResult) {
        return Arguments.of(name, sharedResult);
    }

    /**
     * Each JS object's bookkeeping runs after {@code createNewResource}, on the thread that completes it. Workflow
     * import reads the workflow from Mongo there, so two JS objects can write to the result at the same time. This
     * test holds one result collection's lock while the second JS object's bookkeeping runs on another thread. The
     * bookkeeping must wait for the lock, and the result must then hold both JS objects.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("collectionResults")
    void should_waitForTheResultLock_when_collectionBookkeepingRunsOnAnotherThread(
            String resultName, Function<ImportActionCollectionResultDTO, Object> lockedResult) {
        // Given
        ActionCollection collectionA = jsObject(FILE_ID_A, "JSObject1");
        ActionCollection collectionB = jsObject(FILE_ID_B, "JSObject2");
        Application application = new Application();
        ApplicationJson applicationJson = new ApplicationJson();
        applicationJson.setActionCollectionList(List.of(collectionA, collectionB));
        MappedImportableResourcesDTO mappedImportableResourcesDTO = new MappedImportableResourcesDTO();
        ImportingMetaDTO importingMetaDTO = ImportingMetaDTO.builder()
                .workspaceId("workspace-id")
                .artifactType(FieldName.APPLICATION)
                .appendToArtifact(false)
                .isPartialImport(false)
                .build();

        when(applicationImportableService.getExistingResourcesInCurrentArtifactFlux(application))
                .thenReturn(Flux.empty());
        when(applicationImportableService.createNewResource(any(), same(collectionA), any()))
                .thenReturn(Mono.fromCallable(() -> saved(collectionA, SAVED_ID_A)));
        when(applicationImportableService.createNewResource(any(), same(collectionB), any()))
                .thenReturn(callbackThread.emitWhenReleased(() -> saved(collectionB, SAVED_ID_B)));
        when(actionCollectionService.bulkValidateAndInsertActionCollectionInRepository(anyList()))
                .thenReturn(Mono.empty());
        when(actionCollectionService.bulkValidateAndUpdateActionCollectionInRepository(anyList()))
                .thenReturn(Mono.empty());

        // When
        // JS object A completes on this thread while the import is subscribed. JS object B waits on the callback
        // thread.
        CompletableFuture<Void> importResult = actionCollectionImportableService
                .importEntities(
                        importingMetaDTO,
                        mappedImportableResourcesDTO,
                        Mono.empty(),
                        Mono.just(application),
                        applicationJson)
                .toFuture();
        ImportActionCollectionResultDTO result = mappedImportableResourcesDTO.getActionCollectionResultDTO();
        boolean waitedForLock = callbackThread.waitsForLockOf(lockedResult.apply(result), importResult);

        // Then
        assertThat(waitedForLock)
                .as("bookkeeping of JS object B waits while the test holds the lock of %s", resultName)
                .isTrue();
        StepVerifier.create(Mono.fromFuture(importResult)).expectComplete().verify(Duration.ofSeconds(10));
        assertThat(result.getSavedActionCollectionIds()).containsExactlyInAnyOrder(SAVED_ID_A, SAVED_ID_B);
        assertThat(result.getSavedActionCollectionMap())
                .containsEntry(FILE_ID_A, collectionA)
                .containsEntry(FILE_ID_B, collectionB);
    }

    private static ActionCollection jsObject(String fileId, String name) {
        ActionCollectionDTO collectionDTO = new ActionCollectionDTO();
        collectionDTO.setName(name);
        collectionDTO.setPageId(PAGE_ID);
        ActionCollection collection = new ActionCollection();
        collection.setId(fileId);
        collection.setUnpublishedCollection(collectionDTO);
        return collection;
    }

    private static ActionCollection saved(ActionCollection collection, String savedId) {
        collection.setId(savedId);
        return collection;
    }
}
