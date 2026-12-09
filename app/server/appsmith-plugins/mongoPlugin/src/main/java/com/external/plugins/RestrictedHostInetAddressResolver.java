package com.external.plugins;

import com.appsmith.util.PlatformDatastore;
import com.appsmith.util.RestrictedHostFilter;
import com.mongodb.spi.dns.InetAddressResolver;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.List;

/**
 * The Mongo driver's {@link InetAddressResolver}, installed on every client the plugin creates. The driver asks it for
 * the addresses of each server it connects to, including servers discovered through a {@code mongodb+srv} seed. Every
 * host resolves through {@link RestrictedHostFilter#resolveAllIfAllowed(String, PlatformDatastore)}, so the addresses
 * the driver dials are the addresses the restricted host policy approved, and the hosts of the platform's own MongoDB
 * are refused. A connection to a blocked host is refused at connect time, even when the host resolved to an allowed
 * address when the datasource was created. When an operator turned the policy off
 * ({@link MongoHostPolicy}), every host resolves without the check.
 *
 * <p>A host that does not resolve surfaces as the driver's usual connection failure.
 */
public final class RestrictedHostInetAddressResolver implements InetAddressResolver {

    @Override
    public List<InetAddress> lookupByName(String host) throws UnknownHostException {
        if (!MongoHostPolicy.isEnforced()) {
            return Arrays.asList(InetAddress.getAllByName(host));
        }
        return Arrays.asList(RestrictedHostFilter.resolveAllIfAllowed(host, PlatformDatastore.MONGODB));
    }
}
