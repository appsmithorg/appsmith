package com.external.plugins.exceptions;

import lombok.AccessLevel;
import lombok.NoArgsConstructor;

@NoArgsConstructor(access = AccessLevel.PRIVATE) // To prevent instantiation
public class DatabricksErrorMessages {

    public static final String INVALID_JDBC_URL_ERROR_MSG = "The JDBC URL must use the jdbc:databricks:// protocol.";
    public static final String DS_LOCAL_STAGING_SETTING_NOT_ALLOWED_ERROR_MSG =
            "The JDBC URL cannot set StagingAllowedLocalPaths. Remove it from the URL.";
    public static final String DS_INVALID_HOST_ERROR_MSG =
            "Host cannot contain semicolons, equals signs, or control characters.";
    public static final String DS_UNREADABLE_JDBC_URL_ERROR_MSG =
            "The JDBC URL could not be read. Check that it follows the Databricks JDBC URL format.";
    public static final String QUERY_EXECUTION_FAILED_ERROR_MSG = "Your query failed to execute. ";
}
