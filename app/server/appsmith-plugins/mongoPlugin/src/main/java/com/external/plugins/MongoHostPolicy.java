package com.external.plugins;

import com.appsmith.util.RestrictedHostFilter;

/**
 * Decides whether the Mongo plugin applies the restricted host policy. The policy applies unless an operator turns it
 * off for every plugin with {@code APPSMITH_DISABLE_SSRF_FILTER=true}, or for the Mongo plugin only with
 * {@code APPSMITH_DISABLE_MONGODB_SSRF_FILTER=true}, for example so that datasources can reach the instance's own
 * MongoDB. Both variables are read once at startup.
 */
final class MongoHostPolicy {

    static final String DISABLE_ENV_VAR = "APPSMITH_DISABLE_MONGODB_SSRF_FILTER";

    private static final boolean INITIAL_DISABLED = isSwitchOn(System.getenv(DISABLE_ENV_VAR));

    private static volatile boolean disabled = INITIAL_DISABLED;

    private MongoHostPolicy() {}

    /** True unless an operator turned the restricted host policy off for every plugin or for the Mongo plugin. */
    static boolean isEnforced() {
        return !disabled && !RestrictedHostFilter.isSsrfFilterDisabled();
    }

    /** A switch is on when its value is {@code true} in any letter case, as for {@code APPSMITH_DISABLE_SSRF_FILTER}. */
    static boolean isSwitchOn(String value) {
        return "true".equalsIgnoreCase(value);
    }

    /** Visible for testing only. Pairs with the {@code APPSMITH_DISABLE_MONGODB_SSRF_FILTER} env var. */
    static void setDisabledForTesting(boolean value) {
        disabled = value;
    }

    /** Visible for testing only. Restores the value read at startup. */
    static void resetDisabledForTesting() {
        disabled = INITIAL_DISABLED;
    }
}
