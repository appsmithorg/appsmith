package com.appsmith.server.dtos;

import com.appsmith.server.domains.NewAction;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Result of importing the actions of an artifact.
 *
 * <p>The importer writes to this object from callbacks that can run on several threads at the same time, so every
 * collection it writes to is synchronized. The existing entities are set once, before those callbacks run. A caller
 * that iterates a synchronized collection must hold its lock, as {@link Collections#synchronizedMap} requires, or use
 * {@code forEach}, which takes the lock. A stream does not take it.
 */
@Getter
public class ImportActionResultDTO {
    private final List<String> importedActionIds;

    @Setter
    private Collection<NewAction> existingActions;

    // Map which will be used to store actionIds from imported file to actual actionIds from DB
    // this will eventually be used to update on page load actions
    private final Map<String, String> actionIdMap;

    // Map which will be used to store unpublished collectionId from imported file to
    // actual actionIds from DB, format for value will be <defaultActionId, actionId>
    // for more details please check defaultToBranchedActionIdsMap {@link ActionCollectionDTO}
    private final Map<String, Map<String, String>> unpublishedCollectionIdToActionIdsMap;

    // Map which will be used to store published collectionId from imported file to
    // actual actionIds from DB, format for value will be <defaultActionId, actionId>
    // for more details please check defaultToBranchedActionIdsMap{@link ActionCollectionDTO}
    private final Map<String, Map<String, String>> publishedCollectionIdToActionIdsMap;

    public ImportActionResultDTO() {
        importedActionIds = Collections.synchronizedList(new ArrayList<>());
        actionIdMap = Collections.synchronizedMap(new HashMap<>());
        unpublishedCollectionIdToActionIdsMap = Collections.synchronizedMap(new HashMap<>());
        publishedCollectionIdToActionIdsMap = Collections.synchronizedMap(new HashMap<>());
    }

    /**
     * Records that the unpublished version of an action belongs to the collection with the given id from the file.
     */
    public void addUnpublishedCollectionActionId(String collectionId, String baseActionId, String actionId) {
        addCollectionActionId(unpublishedCollectionIdToActionIdsMap, collectionId, baseActionId, actionId);
    }

    /**
     * Records that the published version of an action belongs to the collection with the given id from the file.
     */
    public void addPublishedCollectionActionId(String collectionId, String baseActionId, String actionId) {
        addCollectionActionId(publishedCollectionIdToActionIdsMap, collectionId, baseActionId, actionId);
    }

    private static void addCollectionActionId(
            Map<String, Map<String, String>> collectionIdToActionIdsMap,
            String collectionId,
            String baseActionId,
            String actionId) {
        // The synchronized map runs computeIfAbsent under its lock, so two callers for the same collection share one
        // inner map. The inner map is synchronized too, because both then write to it.
        collectionIdToActionIdsMap
                .computeIfAbsent(collectionId, ignored -> Collections.synchronizedMap(new HashMap<>()))
                .put(baseActionId, actionId);
    }

    /**
     * Method to get a gist of the result. Primarily used for logging.
     * @return
     */
    public String getGist() {
        return String.format(
                "existing actions: %d, imported actions: %d", existingActions.size(), importedActionIds.size());
    }
}
