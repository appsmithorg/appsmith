package com.appsmith.server.newactions.importable;

import com.appsmith.external.models.ActionDTO;
import com.appsmith.external.models.PluginType;
import com.appsmith.server.actioncollections.base.ActionCollectionService;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.NewAction;
import com.appsmith.server.domains.NewPage;
import com.appsmith.server.dtos.ApplicationJson;
import com.appsmith.server.dtos.ImportActionResultDTO;
import com.appsmith.server.dtos.ImportingMetaDTO;
import com.appsmith.server.dtos.MappedImportableResourcesDTO;
import com.appsmith.server.imports.importable.artifactbased.ArtifactBasedImportableService;
import com.appsmith.server.newactions.base.NewActionService;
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
import reactor.util.function.Tuples;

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
class NewActionImportableServiceCEImplTest {

    private static final String PAGE_ID = "page-id";
    private static final String COLLECTION_ID = "Page1_JSObject1";
    private static final String FILE_ID_A = "Page1_JSObject1.first";
    private static final String FILE_ID_B = "Page1_JSObject1.second";
    private static final String SAVED_ID_A = "saved-action-a";
    private static final String SAVED_ID_B = "saved-action-b";

    @Mock
    private NewActionService newActionService;

    @Mock
    private ActionCollectionService actionCollectionService;

    @Mock
    private ArtifactBasedImportableService<NewAction, Application> applicationImportableService;

    @InjectMocks
    private NewActionImportableServiceCEImpl newActionImportableService;

    private LockProbeCallbackThread callbackThread;

    @BeforeEach
    void setUp() {
        callbackThread = new LockProbeCallbackThread();
    }

    @AfterEach
    void tearDown() {
        callbackThread.close();
    }

    static Stream<Arguments> actionResults() {
        return Stream.of(
                actionResult("importedActionIds", ImportActionResultDTO::getImportedActionIds),
                actionResult("actionIdMap", ImportActionResultDTO::getActionIdMap),
                actionResult(
                        "unpublishedCollectionIdToActionIdsMap",
                        ImportActionResultDTO::getUnpublishedCollectionIdToActionIdsMap),
                actionResult(
                        "inner map of unpublishedCollectionIdToActionIdsMap",
                        result -> result.getUnpublishedCollectionIdToActionIdsMap()
                                .get(COLLECTION_ID)),
                actionResult(
                        "publishedCollectionIdToActionIdsMap",
                        ImportActionResultDTO::getPublishedCollectionIdToActionIdsMap),
                actionResult(
                        "inner map of publishedCollectionIdToActionIdsMap",
                        result ->
                                result.getPublishedCollectionIdToActionIdsMap().get(COLLECTION_ID)));
    }

    private static Arguments actionResult(String name, Function<ImportActionResultDTO, Object> sharedResult) {
        return Arguments.of(name, sharedResult);
    }

    /**
     * Each action's bookkeeping runs after {@code createNewResource}, on the thread that completes it. Workflow import
     * reads the workflow from Mongo there, so two actions can write to the result at the same time. This test holds
     * one result collection's lock while the second action's bookkeeping runs on another thread. The bookkeeping must
     * wait for the lock, and the result must then hold both actions.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("actionResults")
    void should_waitForTheResultLock_when_actionBookkeepingRunsOnAnotherThread(
            String resultName, Function<ImportActionResultDTO, Object> lockedResult) {
        // Given
        NewAction actionA = jsFunction(FILE_ID_A, "JSObject1.first");
        NewAction actionB = jsFunction(FILE_ID_B, "JSObject1.second");
        Application application = new Application();
        ApplicationJson applicationJson = new ApplicationJson();
        applicationJson.setActionList(List.of(actionA, actionB));
        MappedImportableResourcesDTO mappedImportableResourcesDTO = new MappedImportableResourcesDTO();
        ImportingMetaDTO importingMetaDTO = ImportingMetaDTO.builder()
                .workspaceId("workspace-id")
                .artifactType(FieldName.APPLICATION)
                .appendToArtifact(false)
                .isPartialImport(false)
                .build();

        when(applicationImportableService.getExistingResourcesInCurrentArtifactFlux(application))
                .thenReturn(Flux.empty());
        NewPage page = new NewPage();
        page.setId(PAGE_ID);
        when(applicationImportableService.updateContextInResource(any(), any(), any()))
                .thenReturn(page);
        when(applicationImportableService.createNewResource(any(), same(actionA), any()))
                .thenReturn(Mono.fromCallable(() -> saved(actionA, SAVED_ID_A)));
        when(applicationImportableService.createNewResource(any(), same(actionB), any()))
                .thenReturn(callbackThread.emitWhenReleased(() -> saved(actionB, SAVED_ID_B)));
        when(newActionService.validateActionsBeforeImport(any(), anyList(), anyList()))
                .thenAnswer(invocation -> Mono.just(Tuples.of(
                        invocation.<List<NewAction>>getArgument(1), invocation.<List<NewAction>>getArgument(2))));
        when(newActionService.bulkInsertActions(anyList())).thenReturn(Mono.empty());
        when(newActionService.bulkUpdateActions(anyList())).thenReturn(Mono.empty());

        // When
        // Action A completes on this thread while the import is subscribed. Action B waits on the callback thread.
        CompletableFuture<Void> importResult = newActionImportableService
                .importEntities(
                        importingMetaDTO,
                        mappedImportableResourcesDTO,
                        Mono.empty(),
                        Mono.just(application),
                        applicationJson)
                .toFuture();
        ImportActionResultDTO result = mappedImportableResourcesDTO.getActionResultDTO();
        Object sharedResult = lockedResult.apply(result);
        assertThat(sharedResult).as(resultName).isNotNull();
        boolean waitedForLock = callbackThread.waitsForLockOf(sharedResult, importResult);

        // Then
        assertThat(waitedForLock)
                .as("bookkeeping of action B waits while the test holds the lock of %s", resultName)
                .isTrue();
        StepVerifier.create(Mono.fromFuture(importResult)).expectComplete().verify(Duration.ofSeconds(10));
        assertThat(result.getImportedActionIds()).containsExactlyInAnyOrder(SAVED_ID_A, SAVED_ID_B);
        assertThat(result.getActionIdMap()).containsEntry(FILE_ID_A, SAVED_ID_A).containsEntry(FILE_ID_B, SAVED_ID_B);
        assertThat(result.getUnpublishedCollectionIdToActionIdsMap().get(COLLECTION_ID))
                .containsOnlyKeys(SAVED_ID_A, SAVED_ID_B);
        assertThat(result.getPublishedCollectionIdToActionIdsMap().get(COLLECTION_ID))
                .containsOnlyKeys(SAVED_ID_A, SAVED_ID_B);
    }

    private static NewAction jsFunction(String fileId, String fullyQualifiedName) {
        NewAction action = new NewAction();
        action.setId(fileId);
        action.setPluginType(PluginType.JS);
        action.setUnpublishedAction(jsFunctionDTO(fullyQualifiedName));
        action.setPublishedAction(jsFunctionDTO(fullyQualifiedName));
        return action;
    }

    private static ActionDTO jsFunctionDTO(String fullyQualifiedName) {
        ActionDTO actionDTO = new ActionDTO();
        actionDTO.setName(fullyQualifiedName.substring(fullyQualifiedName.indexOf('.') + 1));
        actionDTO.setFullyQualifiedName(fullyQualifiedName);
        actionDTO.setPageId(PAGE_ID);
        actionDTO.setCollectionId(COLLECTION_ID);
        return actionDTO;
    }

    private static NewAction saved(NewAction action, String savedId) {
        action.setId(savedId);
        return action;
    }
}
