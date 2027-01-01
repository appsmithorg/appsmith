package com.appsmith.server.newpages.base;

import com.appsmith.external.git.constants.ce.RefType;
import com.appsmith.server.acl.AclPermission;
import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.ApplicationMode;
import com.appsmith.server.domains.Layout;
import com.appsmith.server.domains.NewPage;
import com.appsmith.server.dtos.ApplicationPagesDTO;
import com.appsmith.server.dtos.PageDTO;
import com.appsmith.server.services.CrudService;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;

public interface NewPageServiceCE extends CrudService<NewPage, String> {

    Mono<PageDTO> getPageByViewMode(NewPage newPage, Boolean viewMode);

    Mono<NewPage> findById(String pageId, AclPermission aclPermission);

    Mono<PageDTO> findPageById(String pageId, AclPermission aclPermission, Boolean view);

    Flux<PageDTO> findByApplicationId(String applicationId, AclPermission permission, Boolean view);

    Flux<NewPage> findByBasePageId(String basePageId, AclPermission permission, List<String> projectedFieldNames);

    Flux<NewPage> findNewPagesByApplicationId(String applicationId, AclPermission permission);

    Flux<NewPage> findNewPagesByApplicationId(
            String applicationId, AclPermission permission, List<String> includeFields);

    Mono<PageDTO> saveUnpublishedPage(PageDTO page);

    /**
     * Saves the unpublished page only if the stored page's `updatedAt` still equals {@code expectedUpdatedAt}.
     *
     * <ul>
     *   <li>Written: emits the page as written, with the new `updatedAt`.
     *   <li>Page missing or no edit permission: fails with {@code ACL_NO_RESOURCE_FOUND}.
     *   <li>Page changed since {@code expectedUpdatedAt}: fails with {@code STALE_LAYOUT_UPDATE}.
     * </ul>
     */
    Mono<NewPage> saveUnpublishedPageIfUnchanged(PageDTO page, Instant expectedUpdatedAt);

    Mono<PageDTO> createDefault(PageDTO object);

    Mono<PageDTO> findByIdAndLayoutsId(String pageId, String layoutId, AclPermission aclPermission, Boolean view);

    // Same lookup as findByIdAndLayoutsId, but emits the stored NewPage so the caller can read fields such as
    // `updatedAt` that the PageDTO does not carry.
    Mono<NewPage> findNewPageByIdAndLayoutsId(
            String pageId, String layoutId, AclPermission aclPermission, Boolean view);

    Mono<PageDTO> findByNameAndViewMode(String name, AclPermission permission, Boolean view);

    Mono<Void> deleteAll();

    Mono<ApplicationPagesDTO> findApplicationPages(
            String branchedApplicationId, String branchedPageId, ApplicationMode mode);

    Mono<ApplicationPagesDTO> findApplicationPagesByBranchedApplicationIdAndViewMode(
            String branchedApplicationId, Boolean view, boolean markApplicationAsRecentlyAccessed);

    Layout createDefaultLayout();

    Mono<PageDTO> findByNameAndApplicationIdAndViewMode(
            String name, String applicationId, AclPermission permission, Boolean view);

    Mono<Void> archivePagesByApplicationId(String applicationId, AclPermission permission);

    Mono<PageDTO> updatePage(String pageId, PageDTO page);

    Mono<NewPage> save(NewPage page);

    Mono<NewPage> archive(NewPage page);

    Mono<NewPage> archiveById(String id);

    Mono<Boolean> archiveByIds(Collection<String> idList);

    Mono<Boolean> archiveByIdsInApplication(String applicationId, Collection<String> idList);

    Mono<NewPage> archiveByIdWithoutPermission(String id);

    Flux<NewPage> saveAll(List<NewPage> pages);

    Mono<String> getNameByPageId(String pageId, boolean isPublishedName);

    Mono<NewPage> findByRefTypeAndRefNameAndBasePageId(
            RefType refType,
            String refName,
            String defaultPageId,
            AclPermission permission,
            List<String> projectedFieldNames);

    Mono<NewPage> findByRefTypeAndRefNameAndBasePageIdAndApplicationMode(
            RefType refType, String refName, String basePageId, ApplicationMode mode);

    Mono<String> findRefPageId(RefType refType, String refName, String basePageId, AclPermission permission);

    Mono<Void> publishPages(Collection<String> pageIds, AclPermission permission);

    Flux<NewPage> findAllByApplicationIds(List<String> applicationIds, List<String> includedFields);

    ApplicationPagesDTO getApplicationPagesDTO(Application application, List<NewPage> newPages, boolean viewMode);

    Mono<ApplicationPagesDTO> createApplicationPagesDTO(
            Application branchedApplication, List<NewPage> newPages, boolean viewMode, boolean isRecentlyAccessed);

    Mono<String> updateDependencyMap(
            String pageId, Map<String, List<String>> dependencyMap, RefType refType, String refName);

    Flux<PageDTO> findByApplicationIdAndApplicationMode(
            String applicationId, AclPermission permission, ApplicationMode applicationMode);

    Mono<NewPage> findByApplicationIdAndUniquePageSlug(
            String applicationId, String uniquePageName, ApplicationMode applicationMode);

    Mono<NewPage> findByIdAndApplicationMode(String id, ApplicationMode mode);

    Mono<NewPage> findByApplicationIdAndPageSlug(
            String applicationId, String pageSlug, ApplicationMode mode, List<String> projections);
}
