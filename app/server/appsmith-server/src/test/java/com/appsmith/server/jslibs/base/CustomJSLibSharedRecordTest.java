package com.appsmith.server.jslibs.base;

import com.appsmith.external.models.Policy;
import com.appsmith.server.domains.CustomJSLib;
import com.appsmith.server.dtos.CustomJSLibContextDTO;
import com.appsmith.server.dtos.DBOpsType;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.repositories.CustomJSLibRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A custom JS library record is shared by every application that installs the same library, so the
 * install and import paths create a record when none exists and otherwise leave the stored record as it
 * is.
 */
@ExtendWith(MockitoExtension.class)
class CustomJSLibSharedRecordTest {

    private static final String STORED_ID = "stored-library-id";
    private static final String LIBRARY_URL = "https://cdn.example.com/lib.min.js";

    @Mock
    private CustomJSLibRepository repository;

    @InjectMocks
    private CustomJSLibServiceCEImpl customJSLibService;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("install keeps the stored record")
    void should_keepStoredRecord_when_sameLibraryIsInstalledAgain(boolean isForceInstall) {
        // Given
        CustomJSLib stored = storedLibrary();
        when(repository.findUniqueCustomJsLib(any(CustomJSLib.class))).thenReturn(Mono.just(stored));
        lenient()
                .when(repository.save(any(CustomJSLib.class)))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        CustomJSLib incoming = library(Set.of("lib"), LIBRARY_URL);
        incoming.setDocsUrl("https://other.example.com/docs");
        incoming.setDefs(stored.getDefs() + "{\"extra\":\"definitions\"}");

        // When
        Mono<CustomJSLibContextDTO> result =
                customJSLibService.persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(incoming, isForceInstall);

        // Then
        StepVerifier.create(result)
                .assertNext(dto -> assertThat(dto.getUidString()).isEqualTo(stored.getUidString()))
                .verifyComplete();
        verify(repository, never()).save(any(CustomJSLib.class));
    }

    @Test
    @DisplayName("import queues no write for a stored record")
    void should_queueNoWrite_when_importedLibraryMatchesStoredRecord() {
        // Given
        CustomJSLib stored = storedLibrary();
        when(repository.findUniqueCustomJsLib(any(CustomJSLib.class))).thenReturn(Mono.just(stored));
        CustomJSLib incoming = library(Set.of("lib"), LIBRARY_URL);
        incoming.setDefs(stored.getDefs() + "{\"extra\":\"definitions\"}");
        Map<DBOpsType, List<CustomJSLib>> dryOps = new HashMap<>();

        // When
        Mono<CustomJSLibContextDTO> result =
                customJSLibService.persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(incoming, false, dryOps, true);

        // Then
        StepVerifier.create(result)
                .assertNext(dto -> assertThat(dto.getUidString()).isEqualTo(stored.getUidString()))
                .verifyComplete();
        assertThat(dryOps.get(DBOpsType.SAVE)).isNullOrEmpty();
        verify(repository, never()).save(any(CustomJSLib.class));
    }

    @Test
    @DisplayName("a different accessor and URL with the same key is refused")
    void should_rejectLibrary_when_accessorAndUrlDifferFromStoredRecordWithSameKey() {
        // Given
        // These two libraries have different accessor and url values and the same uidString.
        CustomJSLib stored = library(Set.of("a"), "b_c");
        stored.setId(STORED_ID);
        CustomJSLib incoming = library(Set.of("a_b"), "c");
        incoming.setDefs(stored.getDefs() + "{\"extra\":\"definitions\"}");
        assertThat(incoming.getUidString()).isEqualTo(stored.getUidString());
        when(repository.findUniqueCustomJsLib(any(CustomJSLib.class))).thenReturn(Mono.just(stored));
        lenient()
                .when(repository.save(any(CustomJSLib.class)))
                .thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));

        // When
        Mono<CustomJSLibContextDTO> result =
                customJSLibService.persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(incoming, true);

        // Then
        StepVerifier.create(result)
                .expectErrorSatisfies(error -> {
                    assertThat(error).isInstanceOf(AppsmithException.class);
                    assertThat(((AppsmithException) error).getError()).isEqualTo(AppsmithError.INVALID_PARAMETER);
                    assertThat(error.getMessage()).isEqualTo(AppsmithError.INVALID_PARAMETER.getMessage("url"));
                })
                .verify();
        verify(repository, never()).save(any(CustomJSLib.class));
    }

    @Test
    void should_storeOnlyLibraryFields_when_newRecordIsCreated() {
        // Given
        when(repository.findUniqueCustomJsLib(any(CustomJSLib.class))).thenReturn(Mono.empty());
        ArgumentCaptor<CustomJSLib> saved = ArgumentCaptor.forClass(CustomJSLib.class);
        when(repository.save(saved.capture())).thenAnswer(invocation -> Mono.just(invocation.getArgument(0)));
        CustomJSLib incoming = library(Set.of("lib"), LIBRARY_URL);
        addServerOwnedFields(incoming);

        // When
        Mono<CustomJSLibContextDTO> result =
                customJSLibService.persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(incoming, false);

        // Then
        StepVerifier.create(result)
                .assertNext(dto -> assertThat(dto.getUidString()).isEqualTo("lib_" + LIBRARY_URL))
                .verifyComplete();
        assertOnlyLibraryFields(saved.getValue(), incoming);
        assertThat(saved.getValue().getId()).isNull();
    }

    @Test
    void should_queueOnlyLibraryFields_when_importCreatesRecord() {
        // Given
        when(repository.findUniqueCustomJsLib(any(CustomJSLib.class))).thenReturn(Mono.empty());
        CustomJSLib incoming = library(Set.of("lib"), LIBRARY_URL);
        addServerOwnedFields(incoming);
        Map<DBOpsType, List<CustomJSLib>> dryOps = new HashMap<>();

        // When
        Mono<CustomJSLibContextDTO> result =
                customJSLibService.persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(incoming, false, dryOps, true);

        // Then
        StepVerifier.create(result)
                .assertNext(dto -> assertThat(dto.getUidString()).isEqualTo("lib_" + LIBRARY_URL))
                .verifyComplete();
        assertThat(dryOps.get(DBOpsType.SAVE)).hasSize(1);
        CustomJSLib queued = dryOps.get(DBOpsType.SAVE).get(0);
        assertOnlyLibraryFields(queued, incoming);
        assertThat(queued.getId()).isNotEqualTo("caller-chosen-id");
    }

    @Test
    void should_insertWithoutCallerId_when_librariesAreBulkSaved() {
        // Given
        CustomJSLib incoming = library(Set.of("lib"), LIBRARY_URL);
        addServerOwnedFields(incoming);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<CustomJSLib>> saved = ArgumentCaptor.forClass(List.class);
        when(repository.saveAll(saved.capture()))
                .thenAnswer(invocation -> Flux.fromIterable(invocation.getArgument(0)));

        // When
        Flux<CustomJSLib> result = customJSLibService.bulkSave(List.of(incoming));

        // Then
        StepVerifier.create(result).expectNextCount(1).verifyComplete();
        verify(repository).saveAll(anyList());
        assertThat(saved.getValue()).hasSize(1);
        assertThat(saved.getValue().get(0).getId()).isNull();
        assertOnlyLibraryFields(saved.getValue().get(0), incoming);
    }

    private static void addServerOwnedFields(CustomJSLib library) {
        library.setId("caller-chosen-id");
        library.setCreatedAt(Instant.parse("2020-01-01T00:00:00Z"));
        library.setDeletedAt(Instant.parse("2020-01-01T00:00:00Z"));
        library.setCreatedBy("someone-else@example.com");
        library.setModifiedBy("someone-else@example.com");
        Policy policy = Policy.builder()
                .permission("caller-chosen-permission")
                .permissionGroups(Set.of("caller-chosen-group"))
                .build();
        library.setPolicyMap(new HashMap<>(Map.of(policy.getPermission(), policy)));
    }

    private static void assertOnlyLibraryFields(CustomJSLib saved, CustomJSLib incoming) {
        assertThat(saved.getName()).isEqualTo(incoming.getName());
        assertThat(saved.getAccessor()).isEqualTo(incoming.getAccessor());
        assertThat(saved.getUrl()).isEqualTo(incoming.getUrl());
        assertThat(saved.getDocsUrl()).isEqualTo(incoming.getDocsUrl());
        assertThat(saved.getVersion()).isEqualTo(incoming.getVersion());
        assertThat(saved.getDefs()).isEqualTo(incoming.getDefs());
        assertThat(saved.getUidString()).isEqualTo(incoming.getUidString());
        assertThat(saved.getDeletedAt()).isNull();
        assertThat(saved.getCreatedBy()).isNull();
        assertThat(saved.getModifiedBy()).isNull();
        assertThat(saved.getPolicyMap()).isNullOrEmpty();
        assertThat(saved.getCreatedAt()).isNotEqualTo(Instant.parse("2020-01-01T00:00:00Z"));
    }

    private static CustomJSLib storedLibrary() {
        CustomJSLib stored = library(Set.of("lib"), LIBRARY_URL);
        stored.setId(STORED_ID);
        return stored;
    }

    private static CustomJSLib library(Set<String> accessor, String url) {
        return new CustomJSLib("lib", accessor, url, "https://docs.example.com", "1.0.0", "{\"!name\":\"LIB/lib\"}");
    }
}
