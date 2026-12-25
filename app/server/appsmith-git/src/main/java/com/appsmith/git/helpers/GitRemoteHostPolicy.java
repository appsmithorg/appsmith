package com.appsmith.git.helpers;

import com.appsmith.util.RestrictedHostFilter;
import lombok.extern.slf4j.Slf4j;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;

/** Applies the restricted-host policy of {@link RestrictedHostFilter} to Git SSH connections. */
@Slf4j
public final class GitRemoteHostPolicy {

    private static final String BITBUCKET_HOST = "bitbucket.org";
    private static final String BITBUCKET_SSH_HOST = "ssh.bitbucket.org";

    private GitRemoteHostPolicy() {}

    /** Returns the host to open an SSH connection to. Bitbucket Cloud serves Git over SSH on ssh.bitbucket.org. */
    public static String effectiveSshHost(String host) {
        return BITBUCKET_HOST.equalsIgnoreCase(host) ? BITBUCKET_SSH_HOST : host;
    }

    /**
     * Checks the address an SSH connection is about to open. Refuses an unresolved address and an address the policy
     * blocks. Allows every address when {@code APPSMITH_DISABLE_SSRF_FILTER} is {@code true}.
     */
    public static void checkConnectAddress(InetSocketAddress address) throws RestrictedGitHostException {
        if (RestrictedHostFilter.isSsrfFilterDisabled()) {
            return;
        }
        if (address == null
                || address.isUnresolved()
                || RestrictedHostFilter.firstAllowedResolvedAddress(
                                address.getHostString(), new InetAddress[] {address.getAddress()})
                        .isEmpty()) {
            log.warn("Refused a Git SSH connection to {}: restricted-host policy.", address);
            throw new RestrictedGitHostException();
        }
    }

    /**
     * Resolves the host once and returns the address to connect to, as an IP literal. Refuses a host that does not
     * resolve, and a host when the policy blocks it or any of its addresses. Returns the host unchanged when
     * {@code APPSMITH_DISABLE_SSRF_FILTER} is {@code true}, so ssh resolves it and reports its own errors.
     */
    public static String resolveAllowedAddress(String host) throws RestrictedGitHostException {
        if (RestrictedHostFilter.isSsrfFilterDisabled()) {
            return host;
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            log.warn("Refused a Git SSH connection to {}: the host does not resolve.", host);
            throw new RestrictedGitHostException();
        }
        InetAddress allowed = RestrictedHostFilter.firstAllowedResolvedAddress(host, addresses)
                .orElse(null);
        if (allowed == null) {
            log.warn("Refused a Git SSH connection to {}: restricted-host policy.", host);
            throw new RestrictedGitHostException();
        }
        return allowed.getHostAddress();
    }
}
