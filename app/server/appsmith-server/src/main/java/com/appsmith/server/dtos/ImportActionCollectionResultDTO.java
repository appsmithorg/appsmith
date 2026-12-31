package com.appsmith.server.dtos;

import com.appsmith.server.domains.ActionCollection;
import lombok.Getter;
import lombok.Setter;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Result of importing the action collections (JS objects) of an artifact.
 *
 * <p>The importer writes to this object from callbacks that can run on several threads at the same time, so every
 * collection it writes to is synchronized. The existing entities are set once, before those callbacks run. A caller
 * that iterates a synchronized collection must hold its lock, as {@link Collections#synchronizedMap} requires, or use
 * {@code forEach}, which takes the lock. A stream does not take it.
 */
@Getter
public class ImportActionCollectionResultDTO {
    @Setter
    Collection<ActionCollection> existingActionCollections;
    // Map of action collection id from the JSON file to the action collection object that was saved
    private final Map<String, ActionCollection> savedActionCollectionMap = Collections.synchronizedMap(new HashMap<>());

    // list of _id fields of the saved action collections, we'll need them later
    private final List<String> savedActionCollectionIds = Collections.synchronizedList(new ArrayList<>());

    /**
     * Method to get a gist of the result. Primarily used for logging.
     * @return
     */
    public String getGist() {
        return String.format(
                "existing action collections: %d, imported action collections: %d",
                existingActionCollections.size(), savedActionCollectionIds.size());
    }
}
