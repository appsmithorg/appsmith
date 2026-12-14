package com.appsmith.util;

/**
 * A type of datastore that the platform runs for its own state. {@link PlatformDatastoreHosts} keeps the hosts of each
 * type, and a datasource plugin of the same type refuses them through the typed checks of {@link RestrictedHostFilter}.
 */
public enum PlatformDatastore {
    MONGODB,
    POSTGRESQL
}
