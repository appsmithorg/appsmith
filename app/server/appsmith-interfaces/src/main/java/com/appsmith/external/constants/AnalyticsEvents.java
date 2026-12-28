package com.appsmith.external.constants;

import java.util.Locale;

public enum AnalyticsEvents {
    CREATE,
    UPDATE,
    DELETE,
    ARCHIVE,
    VIEW,
    APPLY,
    IMPORT,
    EXPORT,
    CLONE,
    LOGIN,
    LOGOUT,
    FIRST_LOGIN,
    EXECUTE_ACTION("execute_ACTION_TRIGGERED"),
    EXECUTE_INVITE_USERS("execute_INVITE_USERS"),
    UPDATE_LAYOUT,
    PUBLISH_APPLICATION("publish_APPLICATION"),
    FORK,
    TEMPLATE_FORK,
    PAGE_REORDER,
    GENERATE_CRUD_PAGE("generate_CRUD_PAGE"),
    CREATE_SUPERUSER,
    ACTION_RUN_BEHAVIOUR_CHANGED("action_RUN_BEHAVIOUR_CHANGED"),
    SUBSCRIBE_MARKETING_EMAILS,
    UNSUBSCRIBE_MARKETING_EMAILS,
    INSTALLATION_SETUP_COMPLETE("Installation Setup Complete"),
    GIT_CONNECT,
    GIT_PRIVATE_REPO_LIMIT_EXCEEDED,
    GIT_CREATE_BRANCH,
    GIT_COMMIT,
    GIT_PUSH,
    GIT_MERGE,
    GIT_PULL,
    GIT_PRUNE,
    GIT_DISCONNECT,
    GIT_CHECKOUT_BRANCH,
    GIT_CHECKOUT_REMOTE_BRANCH,
    GIT_IMPORT,
    GIT_TEST_CONNECTION,
    GIT_DELETE_BRANCH,
    GIT_DISCARD_CHANGES,
    GIT_RESET_HARD,
    GIT_LIST_BRANCH,
    GIT_RESET,
    GIT_STATUS,
    GIT_STATUS_WITHOUT_FETCH,
    GIT_COMMIT_HISTORY,
    GIT_CLONE,
    GIT_CHECKOUT,
    GIT_SYNC_BRANCH,
    GIT_LIST_LOCAL_BRANCH,
    GIT_MERGE_CHECK,
    GIT_FETCH,
    GIT_ADD_PROTECTED_BRANCH,
    GIT_REMOVE_PROTECTED_BRANCH,
    AUTHENTICATION_METHOD_CONFIGURATION("Authentication Method Configured"),
    INSTANCE_SETTING_UPDATED,
    GENERATE_SSH_KEY("generate_SSH_KEY"),
    UNIT_EXECUTION_TIME,

    // Events to log execution time
    GIT_SERIALIZE_APP_RESOURCES_TO_LOCAL_FILE,
    GIT_DESERIALIZE_APP_RESOURCES_FROM_FILE,

    // Entity refactor related events
    REFACTOR_JSOBJECT,
    REFACTOR_ACTION,
    REFACTOR_JSACTION,
    REFACTOR_WIDGET,

    INVITE_USERS_TO_USER_GROUPS,
    REMOVE_USERS_FROM_USER_GROUPS,
    ASSIGNED_TO_PERMISSION_GROUP,
    UNASSIGNED_FROM_PERMISSION_GROUP,
    ASSIGNED_USERS_TO_PERMISSION_GROUP,
    UNASSIGNED_USERS_FROM_PERMISSION_GROUP,
    ASSIGNED_USER_GROUPS_TO_PERMISSION_GROUP,
    UNASSIGNED_USER_GROUPS_FROM_PERMISSION_GROUP,

    DS_SCHEMA_FETCH_EVENT("Datasource_Schema_Fetch"),

    DS_TEST_EVENT("Test_Datasource_Clicked"),
    DS_TEST_EVENT_SUCCESS("Test_Datasource_Success"),
    DS_TEST_EVENT_FAILED("Test_Datasource_Failed"),

    GIT_STALE_FILE_LOCK_DELETED,
    SERVER_SETUP_COMPLETE("server_setup_complete"),

    PARTIAL_IMPORT,

    PARTIAL_EXPORT,

    COMMUNITY_TEMPLATE_PUBLISHED,

    // MCP (Model Context Protocol) events
    CREATE_MCP_TOKEN("create_MCP_TOKEN"),

    // Static URL events
    STATIC_URL_ENABLED,
    STATIC_URL_DISABLED,
    STATIC_URL_APP_SLUG_UPDATED,
    STATIC_URL_PAGE_SLUG_UPDATED,

    /** Fired when org AI Assistant settings are saved (Segment → Mixpanel). */
    ASK_AI_ORG_CONFIG_UPDATED("ask_ai_ORG_CONFIG_UPDATED"),

    /** API key test or local LLM connection test from AI Assistant admin. */
    ASK_AI_ORG_TEST_RUN("ask_ai_ORG_TEST_RUN"),

    /** Audit log for creating an application snapshot. Not sent to product analytics on its own. */
    APPLICATION_SNAPSHOT_CREATED,
    /** Audit log for publishing an application as a template. */
    APPLICATION_PUBLISHED_AS_TEMPLATE,

    /**
     * A one-time recovery link was generated for an account. An instance administrator generated it, or the
     * emergency command {@code appsmithctl recover-account} did.
     */
    ACCOUNT_RECOVERY_LINK_GENERATED,
    /** A password was set with a recovery link from an instance administrator or the emergency command. */
    ACCOUNT_RECOVERY_COMPLETED,
    /**
     * An SSO sign-in was linked to an account that existed before it: the account then signs in through that
     * provider's user, whatever email the provider sends later.
     */
    SSO_ACCOUNT_LINKED,
    ;

    private final String eventName;

    AnalyticsEvents() {
        this.eventName = name().toLowerCase(Locale.ROOT);
    }

    AnalyticsEvents(String eventName) {
        this.eventName = eventName;
    }

    public String getEventName() {
        return eventName;
    }
}
