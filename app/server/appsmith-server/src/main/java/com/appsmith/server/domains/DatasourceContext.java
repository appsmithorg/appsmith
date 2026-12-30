package com.appsmith.server.domains;

import lombok.Getter;
import lombok.Setter;
import lombok.ToString;

import java.time.Instant;

@Getter
@Setter
@ToString
public class DatasourceContext<T> {
    T connection;

    Instant creationTime;

    /**
     * The updatedAt of the datasource settings this context was created from. Null when the settings had none.
     */
    Instant datasourceUpdatedAt;

    public DatasourceContext() {
        creationTime = Instant.now();
    }
}
