package com.appsmith.server.jslibs.base;

import com.appsmith.external.models.CreatorContextType;
import com.appsmith.server.domains.CustomJSLib;
import com.appsmith.server.dtos.CustomJSLibContextDTO;
import com.appsmith.server.dtos.DBOpsType;
import com.appsmith.server.services.CrudService;
import jakarta.validation.constraints.NotNull;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;
import java.util.Set;

public interface CustomJSLibServiceCE extends CrudService<CustomJSLib, String> {
    Mono<Boolean> addJSLibsToContext(
            @NotNull String branchedContextId,
            CreatorContextType contextType,
            Set<CustomJSLib> jsLibs,
            Boolean isForceInstall);

    Mono<Boolean> removeJSLibFromContext(
            @NotNull String branchedContextId,
            CreatorContextType contextType,
            @NotNull CustomJSLib jsLib,
            Boolean isForceRemove);

    Mono<List<CustomJSLib>> getAllJSLibsInContext(
            @NotNull String branchedContextId, CreatorContextType contextType, Boolean isViewMode);

    /**
     * Creates the shared record of {@code jsLib} when none exists, and otherwise returns the stored record
     * unchanged. A stored record with the same uidString but a different accessor or url is refused. Only the
     * library fields of {@code jsLib} are saved. {@code isForceInstall} does not change a stored record.
     */
    Mono<CustomJSLibContextDTO> persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(
            CustomJSLib jsLib, Boolean isForceInstall);

    /**
     * Same as {@link #persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(CustomJSLib, Boolean)}. With
     * {@code isDryOps}, adds the library to {@code customJSLibsDryOps} for a later bulk save instead of saving
     * it. Import shares that map across concurrent calls, so implementations must add to it with
     * {@link com.appsmith.server.helpers.DryOpsUtils#addDryOp}.
     */
    Mono<CustomJSLibContextDTO> persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(
            CustomJSLib jsLib,
            Boolean isForceInstall,
            Map<DBOpsType, List<CustomJSLib>> customJSLibsDryOps,
            boolean isDryOps);

    Flux<CustomJSLib> getAllVisibleJSLibsInContext(
            @NotNull String branchedContextId, CreatorContextType contextType, String branchName, Boolean isViewMode);

    /**
     * Inserts a list of new CustomJSLib records in one batch. Import uses this for the records it collected.
     * Only the library fields are saved, and an existing record is never replaced.
     *
     * @param customJSLibs List of CustomJSLib entities to save
     * @return Flux of saved CustomJSLib entities
     */
    Flux<CustomJSLib> bulkSave(List<CustomJSLib> customJSLibs);
}
