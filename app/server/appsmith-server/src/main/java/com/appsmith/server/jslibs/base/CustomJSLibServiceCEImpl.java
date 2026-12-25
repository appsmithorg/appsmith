package com.appsmith.server.jslibs.base;

import com.appsmith.external.models.CreatorContextType;
import com.appsmith.server.applications.base.ApplicationService;
import com.appsmith.server.constants.FieldName;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.CustomJSLib;
import com.appsmith.server.dtos.CustomJSLibContextDTO;
import com.appsmith.server.dtos.DBOpsType;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.DryOpsUtils;
import com.appsmith.server.jslibs.context.ContextBasedJsLibService;
import com.appsmith.server.repositories.CustomJSLibRepository;
import com.appsmith.server.services.AnalyticsService;
import com.appsmith.server.services.BaseService;
import com.appsmith.server.solutions.ApplicationPermission;
import jakarta.validation.Validator;
import jakarta.validation.constraints.NotNull;
import lombok.extern.slf4j.Slf4j;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static com.appsmith.server.dtos.CustomJSLibContextDTO.getDTOFromCustomJSLib;

@Slf4j
public class CustomJSLibServiceCEImpl extends BaseService<CustomJSLibRepository, CustomJSLib, String>
        implements CustomJSLibServiceCE {
    protected final ContextBasedJsLibService<Application> applicationContextBasedJsLibService;
    protected final ApplicationService applicationService;
    protected final ApplicationPermission applicationPermission;

    public CustomJSLibServiceCEImpl(
            Validator validator,
            CustomJSLibRepository repository,
            AnalyticsService analyticsService,
            ContextBasedJsLibService<Application> applicationContextBasedJsLibService,
            ApplicationService applicationService,
            ApplicationPermission applicationPermission) {
        super(validator, repository, analyticsService);
        this.applicationContextBasedJsLibService = applicationContextBasedJsLibService;
        this.applicationService = applicationService;
        this.applicationPermission = applicationPermission;
    }

    protected ContextBasedJsLibService<?> getContextBasedService(@NotNull CreatorContextType contextType) {
        return applicationContextBasedJsLibService;
    }

    @Override
    public Mono<Boolean> addJSLibsToContext(
            @NotNull String branchedContextId,
            CreatorContextType contextType,
            @NotNull Set<CustomJSLib> jsLibs,
            Boolean isForceInstall) {
        ContextBasedJsLibService<?> contextBasedService = getContextBasedService(contextType);

        Mono<Set<CustomJSLibContextDTO>> persistedJsLibsMono = Flux.fromIterable(jsLibs)
                .flatMap(jsLib -> persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(jsLib, isForceInstall))
                .collect(Collectors.toSet());
        return contextBasedService
                .getAllVisibleJSLibContextDTOFromContext(branchedContextId, false)
                .zipWith(persistedJsLibsMono)
                .map(tuple -> {
                    /*
                     TODO: try to convert it into a single update op where reading of list is not required
                     Tracked here: https://github.com/appsmithorg/appsmith/issues/18226
                    */
                    Set<CustomJSLibContextDTO> jsLibDTOsInContext = tuple.getT1();
                    Set<CustomJSLibContextDTO> currentJSLibDTOs = tuple.getT2();
                    jsLibDTOsInContext.addAll(currentJSLibDTOs);

                    return jsLibDTOsInContext;
                })
                .flatMap(updatedJSLibDTOSet ->
                        contextBasedService.updateJsLibsInContext(branchedContextId, updatedJSLibDTOSet))
                .map(count -> count > 0);
    }

    @Override
    public Mono<CustomJSLibContextDTO> persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(
            CustomJSLib jsLib, Boolean isForceInstall) {
        return persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(jsLib, isForceInstall, null, false);
    }

    @Override
    public Mono<CustomJSLibContextDTO> persistCustomJSLibMetaDataIfDoesNotExistAndGetDTO(
            CustomJSLib jsLib,
            Boolean isForceInstall,
            Map<DBOpsType, List<CustomJSLib>> customJSLibsDryOps,
            boolean isDryOps) {
        // A library record is shared by every application that installs the same library, so it is
        // insert-only. The install and import paths create the record when none exists and otherwise use
        // the stored record as it is. isForceInstall no longer changes a stored record.
        //
        // The copy keeps only the library fields, so the server derives the uidString from the accessor
        // and url, and owns the id, the audit fields, deletedAt and the policies.
        CustomJSLib libraryFields = copyLibraryFields(jsLib);
        return repository
                .findUniqueCustomJsLib(libraryFields)
                .flatMap(storedJSLib -> {
                    // Different accessor and url values can map to one uidString, so compare the stored
                    // fields before using the record.
                    if (!isSameLibrary(storedJSLib, libraryFields)) {
                        return Mono.error(new AppsmithException(AppsmithError.INVALID_PARAMETER, "url"));
                    }
                    return Mono.just(storedJSLib);
                })
                // Read more why Mono.defer is used here.
                // https://stackoverflow.com/questions/54373920/mono-switchifempty-is-always-called
                .switchIfEmpty(Mono.defer(() -> {
                    if (isDryOps) {
                        libraryFields.updateForBulkWriteOperation();
                        DryOpsUtils.addDryOp(customJSLibsDryOps, DBOpsType.SAVE, libraryFields);
                        return Mono.just(libraryFields);
                    }
                    return repository.save(libraryFields);
                }))
                .map(CustomJSLibContextDTO::getDTOFromCustomJSLib);
    }

    /**
     * Returns a new, unsaved record that holds only the library fields of {@code jsLib}. The constructor
     * derives the uidString from the accessor and url.
     */
    private static CustomJSLib copyLibraryFields(CustomJSLib jsLib) {
        return new CustomJSLib(
                jsLib.getName(),
                jsLib.getAccessor(),
                jsLib.getUrl(),
                jsLib.getDocsUrl(),
                jsLib.getVersion(),
                jsLib.getDefs());
    }

    private static boolean isSameLibrary(CustomJSLib storedJSLib, CustomJSLib jsLib) {
        Set<String> storedAccessor = storedJSLib.getAccessor() == null ? Set.of() : storedJSLib.getAccessor();
        Set<String> accessor = jsLib.getAccessor() == null ? Set.of() : jsLib.getAccessor();
        return storedAccessor.equals(accessor) && Objects.equals(storedJSLib.getUrl(), jsLib.getUrl());
    }

    @Override
    public Mono<Boolean> removeJSLibFromContext(
            @NotNull String branchedContextId,
            CreatorContextType contextType,
            @NotNull CustomJSLib jsLib,
            Boolean isForceRemove) {
        ContextBasedJsLibService<?> contextBasedService = getContextBasedService(contextType);
        return contextBasedService
                .getAllVisibleJSLibContextDTOFromContext(branchedContextId, false)
                .map(jsLibDTOSet -> {
                    /*
                     TODO: try to convert it into a single update op where reading of list is not required
                     Tracked here: https://github.com/appsmithorg/appsmith/issues/18226
                    */
                    CustomJSLibContextDTO currentJSLibDTO = getDTOFromCustomJSLib(jsLib);
                    jsLibDTOSet.remove(currentJSLibDTO);

                    return jsLibDTOSet;
                })
                .flatMap(updatedJSLibDTOList ->
                        contextBasedService.updateJsLibsInContext(branchedContextId, updatedJSLibDTOList))
                .map(count -> count > 0);
    }

    /**
     * Authorization for reading the libraries of {@code branchedContextId}. Every context type resolves to
     * the application service here (see {@link #getContextBasedService}), so the check is the application
     * READ permission for every context type. A context the caller cannot read and a missing context both
     * answer {@link AppsmithError#NO_RESOURCE_FOUND}.
     */
    protected Mono<Void> getReadAuthorizationMono(String branchedContextId, CreatorContextType contextType) {
        return applicationService
                .findById(branchedContextId, applicationPermission.getReadPermission())
                .switchIfEmpty(Mono.error(new AppsmithException(
                        AppsmithError.NO_RESOURCE_FOUND, FieldName.APPLICATION, branchedContextId)))
                .then();
    }

    /**
     * Reads the visible libraries of an already authorized context. Callers run
     * {@link #getReadAuthorizationMono} first and subscribe to this only after it completes.
     */
    protected Mono<List<CustomJSLib>> readVisibleJSLibsInContext(
            String branchedContextId, CreatorContextType contextType, Boolean isViewMode) {
        return getContextBasedService(contextType)
                .getAllVisibleJSLibContextDTOFromContext(branchedContextId, isViewMode)
                .flatMapMany(repository::findCustomJsLibsInContext)
                .collectList()
                .map(jsLibList -> {
                    jsLibList.sort(Comparator.comparing(CustomJSLib::getUidString));
                    return jsLibList;
                });
    }

    @Override
    public Mono<List<CustomJSLib>> getAllJSLibsInContext(
            @NotNull String branchedContextId, CreatorContextType contextType, Boolean isViewMode) {
        // Authorize the resolved context before reading its libraries. Both controller read routes funnel
        // through here.
        return getReadAuthorizationMono(branchedContextId, contextType)
                .then(Mono.defer(() -> readVisibleJSLibsInContext(branchedContextId, contextType, isViewMode)));
    }

    @Override
    public Flux<CustomJSLib> getAllVisibleJSLibsInContext(
            @NotNull String branchedContextId, CreatorContextType contextType, String branchName, Boolean isViewMode) {
        ContextBasedJsLibService<?> contextBasedService = getContextBasedService(contextType);
        return contextBasedService
                .getAllVisibleJSLibContextDTOFromContext(branchedContextId, isViewMode)
                .flatMapMany(repository::findCustomJsLibsInContext);
    }

    @Override
    public Flux<CustomJSLib> bulkSave(List<CustomJSLib> customJSLibs) {
        if (customJSLibs == null || customJSLibs.isEmpty()) {
            return Flux.empty();
        }
        // Library records are insert-only. A copy has no id, so saveAll inserts it, and a record that already
        // exists fails on the unique uidString index instead of being replaced.
        List<CustomJSLib> newRecords = customJSLibs.stream()
                .map(CustomJSLibServiceCEImpl::copyLibraryFields)
                .toList();
        return repository.saveAll(newRecords);
    }
}
