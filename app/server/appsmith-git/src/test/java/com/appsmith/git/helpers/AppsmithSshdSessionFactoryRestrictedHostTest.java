package com.appsmith.git.helpers;

import com.appsmith.util.RestrictedHostFilter;
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil;
import org.bouncycastle.crypto.util.PublicKeyFactory;
import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.api.errors.TransportException;
import org.eclipse.jgit.transport.SshTransport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

class AppsmithSshdSessionFactoryRestrictedHostTest {

    @TempDir
    Path sshDir;

    private ServerSocket listener;
    private final CountDownLatch connected = new CountDownLatch(1);

    @BeforeEach
    void setUp() throws IOException {
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        Thread.ofVirtual().start(this::acceptAndClose);
    }

    @AfterEach
    void tearDown() throws IOException {
        RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        listener.close();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void should_refuseConnection_when_remoteIsLoopbackLiteral(boolean useSystemProxy) throws Exception {
        // Given
        String remote = "ssh://git@127.0.0.1:" + listener.getLocalPort() + "/org/repo.git";

        // When
        Throwable error = catchThrowable(() -> lsRemote(factory(useSystemProxy), remote));

        // Then
        assertThat(error)
                .isInstanceOf(TransportException.class)
                .hasRootCauseInstanceOf(RestrictedGitHostException.class)
                .hasRootCauseMessage("Git remote host is not allowed.");
        assertThat(connected.getCount()).as("connections to the listener").isEqualTo(1);
    }

    @Test
    void should_refuseConnection_when_hostnameResolvesToLoopback() throws Exception {
        // Given
        String remote = "ssh://git@localhost:" + listener.getLocalPort() + "/org/repo.git";

        // When
        Throwable error = catchThrowable(() -> lsRemote(factory(false), remote));

        // Then
        assertThat(error)
                .isInstanceOf(TransportException.class)
                .hasRootCauseInstanceOf(RestrictedGitHostException.class)
                .hasRootCauseMessage("Git remote host is not allowed.");
        assertThat(connected.getCount()).as("connections to the listener").isEqualTo(1);
    }

    @Test
    void should_connect_when_filterIsDisabled() throws Exception {
        // Given
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(true);
        String remote = "ssh://git@127.0.0.1:" + listener.getLocalPort() + "/org/repo.git";

        // When
        Throwable error = catchThrowable(() -> lsRemote(factory(false), remote));

        // Then
        assertThat(connected.await(10, TimeUnit.SECONDS))
                .as("connection to the listener")
                .isTrue();
        assertThat(error).isInstanceOf(TransportException.class);
        assertThat(Stream.iterate(error, Objects::nonNull, Throwable::getCause))
                .noneMatch(RestrictedGitHostException.class::isInstance);
    }

    @ParameterizedTest
    @MethodSource("refusedAddresses")
    void should_refuseConnectAddress_when_policyBlocksIt(InetSocketAddress address) {
        // Given: address comes from refusedAddresses()

        // When
        Throwable error = catchThrowable(() -> GitRemoteHostPolicy.checkConnectAddress(address));

        // Then
        assertThat(error).isInstanceOf(RestrictedGitHostException.class).hasMessage("Git remote host is not allowed.");
    }

    @Test
    void should_allowConnectAddress_when_resolvedToPrivateNetwork() throws Exception {
        // Given
        InetSocketAddress address =
                new InetSocketAddress(InetAddress.getByAddress("git.internal.example", new byte[] {10, 1, 2, 3}), 22);

        // When
        Throwable error = catchThrowable(() -> GitRemoteHostPolicy.checkConnectAddress(address));

        // Then
        assertThat(error).isNull();
    }

    @Test
    void should_allowUnresolvedConnectAddress_when_filterIsDisabled() {
        // Given
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(true);
        InetSocketAddress address = InetSocketAddress.createUnresolved("git.internal.example", 22);

        // When
        Throwable error = catchThrowable(() -> GitRemoteHostPolicy.checkConnectAddress(address));

        // Then
        assertThat(error).isNull();
    }

    static Stream<InetSocketAddress> refusedAddresses() throws IOException {
        return Stream.of(
                new InetSocketAddress(InetAddress.getByAddress("git.internal.example", new byte[] {127, 0, 0, 1}), 22),
                InetSocketAddress.createUnresolved("git.internal.example", 22));
    }

    private void acceptAndClose() {
        while (!listener.isClosed()) {
            try (Socket ignored = listener.accept()) {
                connected.countDown();
            } catch (IOException closed) {
                return;
            }
        }
    }

    private AppsmithSshdSessionFactory factory(boolean useSystemProxy) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        KeyPair keyPair = generator.generateKeyPair();
        String publicKey = "ecdsa-sha2-nistp256 "
                + Base64.getEncoder()
                        .encodeToString(OpenSSHPublicKeyUtil.encodePublicKey(
                                PublicKeyFactory.createKey(keyPair.getPublic().getEncoded())));
        String privateKey =
                Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded());
        AppsmithSshdSessionFactory factory = useSystemProxy
                ? AppsmithSshdSessionFactory.withSystemProxy(privateKey, publicKey)
                : AppsmithSshdSessionFactory.withNoProxy(privateKey, publicKey);
        factory.setHomeDirectory(sshDir.toFile());
        factory.setSshDirectory(sshDir.toFile());
        return factory;
    }

    private static void lsRemote(AppsmithSshdSessionFactory factory, String remote) throws Exception {
        try (factory) {
            Git.lsRemoteRepository()
                    .setRemote(remote)
                    .setTimeout(5)
                    .setTransportConfigCallback(transport -> ((SshTransport) transport).setSshSessionFactory(factory))
                    .call();
        }
    }
}
