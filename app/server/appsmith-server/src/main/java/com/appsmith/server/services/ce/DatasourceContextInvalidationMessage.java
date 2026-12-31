package com.appsmith.server.services.ce;

import com.appsmith.external.models.DatasourceStorage;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.util.StringUtils;

import java.time.Instant;

/**
 * Payload of a {@link DatasourceContextInvalidationChannel} message. Carries just what
 * {@code DatasourceContextService#invalidateDatasourceContextAfterSave} needs to find and destroy the cached connection:
 * the context key (datasource id and environment id) and the plugin that owns the connection. The save time tells which
 * connections already use the saved settings. It is null when the sender does not know it.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record DatasourceContextInvalidationMessage(
        String datasourceId, String environmentId, String pluginId, Long updatedAtMillis) {

    public static DatasourceContextInvalidationMessage from(DatasourceStorage datasourceStorage) {
        return new DatasourceContextInvalidationMessage(
                datasourceStorage.getDatasourceId(),
                datasourceStorage.getEnvironmentId(),
                datasourceStorage.getPluginId(),
                datasourceStorage.getUpdatedAt() == null
                        ? null
                        : datasourceStorage.getUpdatedAt().toEpochMilli());
    }

    public boolean hasAllIds() {
        return StringUtils.hasText(datasourceId) && StringUtils.hasText(environmentId) && StringUtils.hasText(pluginId);
    }

    public DatasourceStorage toDatasourceStorage() {
        DatasourceStorage datasourceStorage = new DatasourceStorage();
        datasourceStorage.setDatasourceId(datasourceId);
        datasourceStorage.setEnvironmentId(environmentId);
        datasourceStorage.setPluginId(pluginId);
        if (updatedAtMillis != null) {
            datasourceStorage.setUpdatedAt(Instant.ofEpochMilli(updatedAtMillis));
        }
        return datasourceStorage;
    }
}
