package com.appsmith.server.solutions;

import com.appsmith.server.configurations.CommonConfig;
import com.appsmith.server.configurations.EmailConfig;
import com.appsmith.server.configurations.GoogleRecaptchaConfig;
import com.appsmith.server.domains.Organization;
import com.appsmith.server.domains.User;
import com.appsmith.server.dtos.TestEmailConfigRequestDTO;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.server.helpers.BlacklistedEnvVariableHelper;
import com.appsmith.server.helpers.EnvFileLock;
import com.appsmith.server.helpers.FileUtils;
import com.appsmith.server.helpers.UserUtils;
import com.appsmith.server.notifications.EmailSender;
import com.appsmith.server.repositories.UserRepository;
import com.appsmith.server.services.AnalyticsService;
import com.appsmith.server.services.AssetService;
import com.appsmith.server.services.ConfigService;
import com.appsmith.server.services.EmailService;
import com.appsmith.server.services.OrganizationService;
import com.appsmith.server.services.PermissionGroupService;
import com.appsmith.server.services.SessionUserService;
import com.appsmith.server.services.UserService;
import com.appsmith.server.solutions.ce.EnvManagerCEImpl;
import com.appsmith.server.solutions.ce.InstanceRestartPublisher;
import com.appsmith.util.RestrictedHostFilter;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import javax.net.SocketFactory;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;

@ExtendWith(SpringExtension.class)
@Slf4j
public class EnvManagerTest {
    EnvManager envManager;

    @MockitoBean
    private SessionUserService sessionUserService;

    @MockitoBean
    private UserService userService;

    @MockitoBean
    private AnalyticsService analyticsService;

    @MockitoBean
    private UserRepository userRepository;

    @MockitoBean
    private EmailSender emailSender;

    @MockitoBean
    private CommonConfig commonConfig;

    @MockitoBean
    private EmailConfig emailConfig;

    @MockitoBean
    private JavaMailSender javaMailSender;

    @MockitoBean
    private GoogleRecaptchaConfig googleRecaptchaConfig;

    @MockitoBean
    private FileUtils fileUtils;

    @MockitoBean
    private ConfigService configService;

    @MockitoBean
    private PermissionGroupService permissionGroupService;

    @MockitoBean
    private UserUtils userUtils;

    @MockitoBean
    private OrganizationService organizationService;

    @MockitoBean
    private ObjectMapper objectMapper;

    @MockitoBean
    AssetService assetService;

    @MockitoBean
    BlacklistedEnvVariableHelper blacklistedEnvVariableHelper;

    private EmailService emailService;

    private InstanceRestartPublisher instanceRestartPublisher;

    @BeforeEach
    public void setup() {
        instanceRestartPublisher = Mockito.mock(InstanceRestartPublisher.class);
        EnvManager realEnvManager = new EnvManagerImpl(
                sessionUserService,
                userService,
                analyticsService,
                userRepository,
                emailSender,
                commonConfig,
                emailConfig,
                javaMailSender,
                googleRecaptchaConfig,
                fileUtils,
                instanceRestartPublisher,
                permissionGroupService,
                configService,
                userUtils,
                organizationService,
                objectMapper,
                emailService,
                blacklistedEnvVariableHelper);

        // Create a spy of the real env manager
        envManager = Mockito.spy(realEnvManager);

        Mockito.when(organizationService.getCurrentUserOrganizationId()).thenReturn(Mono.just("org-id"));
        Mockito.when(blacklistedEnvVariableHelper.getBlacklistedEnvVariableForAppsmithCloud(eq("org-id")))
                .thenReturn(Set.of());
    }

    @Test
    public void simpleSample() {
        final String content =
                "APPSMITH_DB_URL='first value'\nAPPSMITH_REDIS_URL='second value'\n\nAPPSMITH_INSTANCE_NAME='third value'";

        StepVerifier.create(envManager.transformEnvContent(content, Map.of("APPSMITH_DB_URL", "new first value")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_DB_URL='new first value'",
                                    "APPSMITH_REDIS_URL='second value'",
                                    "",
                                    "APPSMITH_INSTANCE_NAME='third value'");
                })
                .verifyComplete();

        StepVerifier.create(envManager.transformEnvContent(content, Map.of("APPSMITH_REDIS_URL", "new second value")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_DB_URL='first value'",
                                    "APPSMITH_REDIS_URL='new second value'",
                                    "",
                                    "APPSMITH_INSTANCE_NAME='third value'");
                })
                .verifyComplete();

        StepVerifier.create(
                        envManager.transformEnvContent(content, Map.of("APPSMITH_INSTANCE_NAME", "new third value")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_DB_URL='first value'",
                                    "APPSMITH_REDIS_URL='second value'",
                                    "",
                                    "APPSMITH_INSTANCE_NAME='new third value'");
                })
                .verifyComplete();

        StepVerifier.create(envManager.transformEnvContent(
                        content,
                        Map.of(
                                "APPSMITH_DB_URL", "new first value",
                                "APPSMITH_INSTANCE_NAME", "new third value")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_DB_URL='new first value'",
                                    "APPSMITH_REDIS_URL='second value'",
                                    "",
                                    "APPSMITH_INSTANCE_NAME='new third value'");
                })
                .verifyComplete();
    }

    @Test
    public void emptyValues() {
        final String content = "APPSMITH_DB_URL=first value\nAPPSMITH_REDIS_URL=\n\nAPPSMITH_INSTANCE_NAME=third value";

        StepVerifier.create(envManager.transformEnvContent(content, Map.of("APPSMITH_REDIS_URL", "new second value")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_DB_URL=first value",
                                    "APPSMITH_REDIS_URL='new second value'",
                                    "",
                                    "APPSMITH_INSTANCE_NAME=third value");
                })
                .verifyComplete();

        StepVerifier.create(envManager.transformEnvContent(content, Map.of("APPSMITH_REDIS_URL", "")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_DB_URL=first value",
                                    "APPSMITH_REDIS_URL=",
                                    "",
                                    "APPSMITH_INSTANCE_NAME=third value");
                })
                .verifyComplete();
    }

    @Test
    public void quotedValues() {
        final String content =
                "APPSMITH_DB_URL='first value'\nAPPSMITH_REDIS_URL=\"quoted value\"\n\nAPPSMITH_INSTANCE_NAME='third value'";

        StepVerifier.create(envManager.transformEnvContent(
                        content,
                        Map.of(
                                "APPSMITH_DB_URL", "new first value",
                                "APPSMITH_REDIS_URL", "new second value")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_DB_URL='new first value'",
                                    "APPSMITH_REDIS_URL='new second value'",
                                    "",
                                    "APPSMITH_INSTANCE_NAME='third value'");
                })
                .verifyComplete();

        StepVerifier.create(envManager.transformEnvContent(content, Map.of("APPSMITH_REDIS_URL", "")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_DB_URL='first value'",
                                    "APPSMITH_REDIS_URL=",
                                    "",
                                    "APPSMITH_INSTANCE_NAME='third value'");
                })
                .verifyComplete();

        StepVerifier.create(envManager.transformEnvContent(
                        content,
                        Map.of(
                                "APPSMITH_INSTANCE_NAME", "Sponge-bob's Instance",
                                "APPSMITH_REDIS_URL", "value with \" char in it")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_DB_URL='first value'",
                                    "APPSMITH_REDIS_URL='value with \" char in it'",
                                    "",
                                    "APPSMITH_INSTANCE_NAME='Sponge-bob'\"'\"'s Instance'");
                })
                .verifyComplete();
    }

    @Test
    public void parseEmptyValues() {

        assertThat(envManager.parseToMap(
                        "APPSMITH_DB_URL='first value'\nAPPSMITH_REDIS_URL=\n\nAPPSMITH_INSTANCE_NAME='third value'"))
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "APPSMITH_DB_URL", "first value",
                        "APPSMITH_REDIS_URL", "",
                        "APPSMITH_INSTANCE_NAME", "third value"));
    }

    @Test
    public void parseQuotedValues() {

        assertThat(
                        envManager.parseToMap(
                                "APPSMITH_DB_URL=first\nAPPSMITH_REDIS_URL=\"quoted value\"\n\nAPPSMITH_INSTANCE_NAME='third value'"))
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "APPSMITH_DB_URL", "first",
                        "APPSMITH_REDIS_URL", "quoted value",
                        "APPSMITH_INSTANCE_NAME", "third value"));

        assertThat(envManager.parseToMap("APPSMITH_INSTANCE_NAME=\"Sponge-bob's Instance\""))
                .containsExactlyInAnyOrderEntriesOf(Map.of("APPSMITH_INSTANCE_NAME", "Sponge-bob's Instance"));
    }

    @Test
    public void parseTestWithEscapes() {
        assertThat(envManager.parseToMap(
                        "APPSMITH_ALLOWED_FRAME_ANCESTORS=\"'\"'none'\"'\"\nAPPSMITH_REDIS_URL='second\" value'\n"))
                .containsExactlyInAnyOrderEntriesOf(Map.of(
                        "APPSMITH_ALLOWED_FRAME_ANCESTORS", "'none'",
                        "APPSMITH_REDIS_URL", "second\" value"));
    }

    @Test
    public void disallowedVariable() {
        final String content =
                "APPSMITH_DB_URL=first value\nDISALLOWED_NASTY_STUFF=\"quoted value\"\n\nAPPSMITH_INSTANCE_NAME=third value";

        StepVerifier.create(envManager.transformEnvContent(
                        content,
                        Map.of(
                                "APPSMITH_DB_URL", "new first value",
                                "DISALLOWED_NASTY_STUFF", "new second value")))
                .expectErrorMatches(throwable -> throwable instanceof AppsmithException
                        && ((AppsmithException) throwable).getError().equals(AppsmithError.GENERIC_BAD_REQUEST))
                .verify();
    }

    @Test
    public void addNewVariable() {
        final String content =
                "APPSMITH_DB_URL='first value'\nAPPSMITH_REDIS_URL='quoted value'\n\nAPPSMITH_INSTANCE_NAME='third value'";

        StepVerifier.create(envManager.transformEnvContent(
                        content,
                        Map.of(
                                "APPSMITH_DB_URL", "new first value",
                                "APPSMITH_DISABLE_TELEMETRY", "false")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_DB_URL='new first value'",
                                    "APPSMITH_REDIS_URL='quoted value'",
                                    "",
                                    "APPSMITH_INSTANCE_NAME='third value'",
                                    "APPSMITH_DISABLE_TELEMETRY=false");
                })
                .verifyComplete();
    }

    @Test
    public void setValueWithQuotes() {
        final String content =
                "APPSMITH_DB_URL='first value'\nAPPSMITH_REDIS_URL='quoted value'\n\nAPPSMITH_INSTANCE_NAME='third value'";

        StepVerifier.create(envManager.transformEnvContent(
                        content,
                        Map.of(
                                "APPSMITH_DB_URL", "'just quotes'",
                                "APPSMITH_DISABLE_TELEMETRY", "some quotes 'inside' it")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_DB_URL=\"'\"'just quotes'\"'\"",
                                    "APPSMITH_REDIS_URL='quoted value'",
                                    "",
                                    "APPSMITH_INSTANCE_NAME='third value'",
                                    "APPSMITH_DISABLE_TELEMETRY='some quotes '\"'\"'inside'\"'\"' it'");
                })
                .verifyComplete();
    }

    @Test
    public void unsafeShellValuesAreQuoted() {
        final String content = "APPSMITH_DISABLE_TELEMETRY=false";

        StepVerifier.create(envManager.transformEnvContent(
                        content, Map.of("APPSMITH_DISABLE_TELEMETRY", "$(touch${IFS}/tmp/pwned)")))
                .assertNext(value ->
                        assertThat(value).containsExactly("APPSMITH_DISABLE_TELEMETRY='$(touch${IFS}/tmp/pwned)'"))
                .verifyComplete();
    }

    @Test
    public void controlCharactersInValuesAreRejected() {
        final String content = "APPSMITH_DISABLE_TELEMETRY=false";

        StepVerifier.create(envManager.transformEnvContent(
                        content,
                        Map.of("APPSMITH_DISABLE_TELEMETRY", "false\nAPPSMITH_JAVA_ARGS=$(touch${IFS}/tmp/pwned)")))
                .expectErrorMatches(throwable -> throwable instanceof AppsmithException
                        && ((AppsmithException) throwable).getError().equals(AppsmithError.INVALID_PARAMETER))
                .verify();
    }

    @Test
    public void sendTestEmail_WhenUserNotSuperUser_ThrowsException() {
        User user = new User();
        user.setEmail("sample-super-user");
        Mockito.when(sessionUserService.getCurrentUser()).thenReturn(Mono.just(user));
        Mockito.when(userService.findByEmail(user.getEmail())).thenReturn(Mono.just(user));
        Mockito.when(userUtils.isCurrentUserSuperUser()).thenReturn(Mono.just(false));

        StepVerifier.create(envManager.sendTestEmail(null))
                .expectErrorMessage(AppsmithError.UNAUTHORIZED_ACCESS.getMessage())
                .verify();
    }

    @Test
    public void restart_whenSuperUser_publishesAndDoesNotRestartLocally() {
        mockSuperUser();
        Mockito.when(instanceRestartPublisher.publish()).thenReturn(Mono.just(1L));

        StepVerifier.create(envManager.restart()).verifyComplete();

        Mockito.verify(instanceRestartPublisher).publish();
        Mockito.verify(envManager, Mockito.never()).restartWithoutAclCheck();
    }

    @Test
    public void restart_whenNoSubscriberReceivesTheMessage_restartsLocally() {
        mockSuperUser();
        Mockito.when(instanceRestartPublisher.publish()).thenReturn(Mono.just(0L));
        Mockito.doReturn(Mono.empty()).when(envManager).restartWithoutAclCheck();

        StepVerifier.create(envManager.restart()).verifyComplete();

        Mockito.verify(envManager).restartWithoutAclCheck();
    }

    @Test
    public void restart_whenCurrentUserIsEmpty_doesNotPublish() {
        Mockito.when(userUtils.isCurrentUserSuperUser()).thenReturn(Mono.just(true));
        Mockito.when(sessionUserService.getCurrentUser()).thenReturn(Mono.empty());

        StepVerifier.create(envManager.restart()).verifyComplete();

        Mockito.verify(instanceRestartPublisher, Mockito.never()).publish();
        Mockito.verify(envManager, Mockito.never()).restartWithoutAclCheck();
    }

    @Test
    public void restart_whenNotSuperUser_doesNotPublish() {
        Mockito.when(userUtils.isCurrentUserSuperUser()).thenReturn(Mono.just(false));

        StepVerifier.create(envManager.restart())
                .expectErrorMessage(AppsmithError.UNAUTHORIZED_ACCESS.getMessage())
                .verify();

        Mockito.verify(instanceRestartPublisher, Mockito.never()).publish();
        Mockito.verify(envManager, Mockito.never()).restartWithoutAclCheck();
    }

    private void mockSuperUser() {
        User user = new User();
        user.setEmail("admin@appsmith.com");
        user.setOrganizationId("org-id");
        Mockito.when(userUtils.isCurrentUserSuperUser()).thenReturn(Mono.just(true));
        Mockito.when(sessionUserService.getCurrentUser()).thenReturn(Mono.just(user));
    }

    private TestEmailConfigRequestDTO buildDto(String smtpHost) {
        return buildDto(smtpHost, 25);
    }

    private TestEmailConfigRequestDTO buildDto(String smtpHost, int port) {
        TestEmailConfigRequestDTO dto = new TestEmailConfigRequestDTO();
        dto.setSmtpHost(smtpHost);
        dto.setSmtpPort(port);
        dto.setFromEmail("test@appsmith.com");
        dto.setStarttlsEnabled(false);
        return dto;
    }

    @ParameterizedTest
    @ValueSource(strings = {"127.0.0.1", "169.254.169.254", "localhost"})
    public void sendTestEmail_WhenBlockedHost_ThrowsException(String host) {
        // Surefire bypasses the SSRF filter JVM-wide (see root pom) for the benefit of tests that
        // use MockWebServer / Testcontainers on loopback. This test explicitly verifies the
        // filter, so re-enable it for the test body.
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            mockSuperUser();

            StepVerifier.create(envManager.sendTestEmail(buildDto(host)))
                    .expectErrorSatisfies(e -> {
                        assertThat(e).isInstanceOf(AppsmithException.class);
                        assertThat(e.getMessage()).contains("Invalid SMTP configuration");
                    })
                    .verify();
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {80, 443, 6379, 8080, 27017, 0, -1})
    public void sendTestEmail_WhenDisallowedPort_ThrowsException(int port) {
        mockSuperUser();

        StepVerifier.create(envManager.sendTestEmail(buildDto("smtp.gmail.com", port)))
                .expectErrorSatisfies(e -> {
                    assertThat(e).isInstanceOf(AppsmithException.class);
                    assertThat(e.getMessage()).contains("Invalid SMTP configuration");
                })
                .verify();
    }

    @Test
    public void buildMailSender_UsesHostnameForTls_NotResolvedIp() throws Exception {
        TestEmailConfigRequestDTO dto = buildDto("smtp.example.com", 587);
        dto.setStarttlsEnabled(true);
        InetAddress resolved = InetAddress.getByAddress("smtp.example.com", new byte[] {(byte) 192, 0, 2, 10});

        JavaMailSenderImpl sender = EnvManagerCEImpl.buildMailSender(dto, resolved);

        // TLS SNI + certificate identity checks run against the sender host, so it must be the
        // hostname the user entered — connecting by IP fails with
        // "No subject alternative names matching IP address" (APP-15713).
        assertThat(sender.getHost()).isEqualTo("smtp.example.com");
        Properties props = sender.getJavaMailProperties();
        assertThat(props.getProperty("mail.smtp.starttls.enable")).isEqualTo("true");
        assertThat(props.get("mail.smtp.socketFactory")).isInstanceOf(SocketFactory.class);
        assertThat(props.getProperty("mail.smtp.socketFactory.fallback")).isEqualTo("false");
        assertThat(props.getProperty("mail.smtp.ssl.checkserveridentity")).isEqualTo("true");
        assertThat(props.get("mail.smtp.connectiontimeout")).isNotNull();
    }

    @Test
    public void buildMailSender_Port465_EnablesImplicitSslWithHostname() throws Exception {
        TestEmailConfigRequestDTO dto = buildDto("smtp.example.com", 465);
        InetAddress resolved = InetAddress.getByAddress("smtp.example.com", new byte[] {(byte) 192, 0, 2, 10});

        JavaMailSenderImpl sender = EnvManagerCEImpl.buildMailSender(dto, resolved);

        assertThat(sender.getHost()).isEqualTo("smtp.example.com");
        Properties props = sender.getJavaMailProperties();
        assertThat(props.getProperty("mail.smtp.ssl.enable")).isEqualTo("true");
        assertThat(props.getProperty("mail.smtp.starttls.enable")).isEqualTo("false");
    }

    @Test
    public void buildMailSender_StarttlsDisabled_KeepsPlaintextProps() throws Exception {
        TestEmailConfigRequestDTO dto = buildDto("smtp.example.com", 587);
        InetAddress resolved = InetAddress.getByAddress("smtp.example.com", new byte[] {(byte) 192, 0, 2, 10});

        JavaMailSenderImpl sender = EnvManagerCEImpl.buildMailSender(dto, resolved);

        Properties props = sender.getJavaMailProperties();
        assertThat(props.getProperty("mail.smtp.starttls.enable")).isEqualTo("false");
        assertThat(props.getProperty("mail.smtp.ssl.enable")).isNull();
    }

    @Test
    public void buildMailSender_AuthProps_FollowUsernamePresence() throws Exception {
        InetAddress resolved = InetAddress.getByAddress("smtp.example.com", new byte[] {(byte) 192, 0, 2, 10});

        TestEmailConfigRequestDTO withAuth = buildDto("smtp.example.com", 587);
        withAuth.setUsername("mailer");
        withAuth.setPassword("secret");
        JavaMailSenderImpl authSender = EnvManagerCEImpl.buildMailSender(withAuth, resolved);
        assertThat(authSender.getJavaMailProperties().getProperty("mail.smtp.auth"))
                .isEqualTo("true");
        assertThat(authSender.getUsername()).isEqualTo("mailer");
        assertThat(authSender.getPassword()).isEqualTo("secret");

        TestEmailConfigRequestDTO noAuth = buildDto("smtp.example.com", 587);
        JavaMailSenderImpl noAuthSender = EnvManagerCEImpl.buildMailSender(noAuth, resolved);
        assertThat(noAuthSender.getJavaMailProperties().getProperty("mail.smtp.auth"))
                .isEqualTo("false");
        assertThat(noAuthSender.getUsername()).isNull();
    }

    @Test
    public void buildMailSender_SocketFactory_ConnectsToValidatedAddressNotEndpoint() throws Exception {
        // The SSRF fix must keep connecting to the address RestrictedHostFilter validated, even
        // though the sender host is now the hostname. JavaMail asks the socket factory for an
        // unconnected socket and then connects it to (host, port) itself — mimic that here, with
        // an endpoint pointing at an unroutable TEST-NET address. The pinned socket must ignore
        // it and reach the validated (loopback) listener instead.
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            TestEmailConfigRequestDTO dto = buildDto("smtp.example.com", 587);
            dto.setStarttlsEnabled(true);

            JavaMailSenderImpl sender = EnvManagerCEImpl.buildMailSender(dto, InetAddress.getLoopbackAddress());
            SocketFactory factory =
                    (SocketFactory) sender.getJavaMailProperties().get("mail.smtp.socketFactory");

            try (Socket socket = factory.createSocket()) {
                socket.connect(new InetSocketAddress("192.0.2.1", server.getLocalPort()), 2000);
                assertThat(socket.getInetAddress().isLoopbackAddress()).isTrue();
            }
            server.accept().close(); // drain the backlog before the next connect

            // The pre-connected overloads must pin the same way.
            try (Socket socket = factory.createSocket("192.0.2.1", server.getLocalPort())) {
                assertThat(socket.getInetAddress().isLoopbackAddress()).isTrue();
            }
        }
    }

    @Test
    public void setEnv_AndGetAll() {
        // Create a test map of environment variables
        Map<String, String> envs = new HashMap<>();
        envs.put("APPSMITH_DB_URL", "mongo-url");
        envs.put("APPSMITH_DISABLE_TELEMETRY", "");

        // Mock the getAll method on the spy to return our test environment variables
        Mockito.doReturn(Mono.just(envs)).when(envManager).getAll();

        // Test the getAllNonEmpty method (which filters out empty values). APPSMITH_DB_URL is
        // secret-classified, so its value must come back masked, never the stored URL.
        StepVerifier.create(envManager.getAllNonEmpty())
                .assertNext(map -> {
                    assertThat(map).hasSize(1);
                    assertThat(map).containsEntry("APPSMITH_DB_URL", "********");
                    assertThat(map).doesNotContainValue("mongo-url");
                    assertThat(map).doesNotContainKey("APPSMITH_DISABLE_TELEMETRY");
                })
                .verifyComplete();
    }

    @Test
    public void getAllNonEmpty_WithMultipleVariables_FiltersEmptyOnes() {
        // Create a test map with multiple environment variables
        Map<String, String> envs = new HashMap<>();
        envs.put("APPSMITH_DB_URL", "mongo-url");
        envs.put("APPSMITH_DISABLE_TELEMETRY", "");
        envs.put("APPSMITH_INSTANCE_NAME", "test-instance");
        envs.put("APPSMITH_ADMIN_EMAILS", "");
        envs.put("APPSMITH_MAIL_HOST", "smtp.example.com");

        // Mock the getAll method on the spy to return our test environment variables
        Mockito.doReturn(Mono.just(envs)).when(envManager).getAll();

        // Test the getAllNonEmpty method (which filters out empty values). Non-secret values stay
        // raw; the secret-classified APPSMITH_DB_URL is masked.
        StepVerifier.create(envManager.getAllNonEmpty())
                .assertNext(map -> {
                    assertThat(map).hasSize(3);
                    assertThat(map).containsEntry("APPSMITH_DB_URL", "********");
                    assertThat(map).containsEntry("APPSMITH_INSTANCE_NAME", "test-instance");
                    assertThat(map).containsEntry("APPSMITH_MAIL_HOST", "smtp.example.com");
                    assertThat(map).doesNotContainKey("APPSMITH_DISABLE_TELEMETRY");
                    assertThat(map).doesNotContainKey("APPSMITH_ADMIN_EMAILS");
                })
                .verifyComplete();
    }

    // === Secret masking in the admin env read-back (APP-15850) ===
    //
    // GET /api/v1/admin/env must never return credential material, even to a super-admin.
    // Values of secret-classified variables are replaced with the fixed mask "********";
    // writes carrying the mask are treated as "unchanged"; the test-email flow resolves
    // masked credentials from the stored values server-side.

    private static final String MASK = "********";

    @Test
    public void getAllNonEmpty_masksSecretClassifiedVariables() {
        Map<String, String> envs = new HashMap<>();
        envs.put("APPSMITH_DB_URL", "mongodb://appsmith:db-sekret@localhost:27017/appsmith");
        envs.put("APPSMITH_REDIS_URL", "redis://:redis-sekret@127.0.0.1:6379");
        envs.put("APPSMITH_MAIL_USERNAME", "smtp-user");
        envs.put("APPSMITH_MAIL_PASSWORD", "smtp-sekret");
        envs.put("APPSMITH_RECAPTCHA_SECRET_KEY", "recaptcha-sekret");
        envs.put("APPSMITH_OAUTH2_GOOGLE_CLIENT_SECRET", "google-sekret");
        envs.put("APPSMITH_OAUTH2_GITHUB_CLIENT_SECRET", "github-sekret");
        envs.put("APPSMITH_INSTANCE_NAME", "my-instance");
        envs.put("APPSMITH_RECAPTCHA_SITE_KEY", "public-site-key");

        Mockito.doReturn(Mono.just(envs)).when(envManager).getAll();

        StepVerifier.create(envManager.getAllNonEmpty())
                .assertNext(map -> {
                    for (String secretKey : List.of(
                            "APPSMITH_DB_URL",
                            "APPSMITH_REDIS_URL",
                            "APPSMITH_MAIL_PASSWORD",
                            "APPSMITH_RECAPTCHA_SECRET_KEY",
                            "APPSMITH_OAUTH2_GOOGLE_CLIENT_SECRET",
                            "APPSMITH_OAUTH2_GITHUB_CLIENT_SECRET")) {
                        assertThat(map).containsEntry(secretKey, MASK);
                    }
                    // Non-secrets stay readable — including the SMTP username (admins need to see
                    // which account is configured) and the deliberately public site key.
                    assertThat(map).containsEntry("APPSMITH_MAIL_USERNAME", "smtp-user");
                    assertThat(map).containsEntry("APPSMITH_INSTANCE_NAME", "my-instance");
                    assertThat(map).containsEntry("APPSMITH_RECAPTCHA_SITE_KEY", "public-site-key");
                    assertThat(map.values()).noneMatch(value -> value.contains("sekret"));
                })
                .verifyComplete();
    }

    @Test
    public void getAllNonEmpty_masksPatternMatchedNamesWithoutExplicitListing() {
        // Fail-closed for future variables: names containing SECRET or ending in _PASSWORD or
        // _TOKEN are masked even when nobody remembered to classify them explicitly.
        Map<String, String> envs = new HashMap<>();
        envs.put("APPSMITH_FUTURE_API_TOKEN", "future-sekret");
        envs.put("APPSMITH_ANOTHER_CLIENT_SECRET", "another-sekret");
        envs.put("APPSMITH_LDAP_BIND_PASSWORD", "ldap-sekret");
        envs.put("APPSMITH_MAIL_HOST", "smtp.example.com");
        envs.put("APPSMITH_RECAPTCHA_SITE_KEY", "public-site-key");

        Mockito.doReturn(Mono.just(envs)).when(envManager).getAll();

        StepVerifier.create(envManager.getAllNonEmpty())
                .assertNext(map -> {
                    assertThat(map).containsEntry("APPSMITH_FUTURE_API_TOKEN", MASK);
                    assertThat(map).containsEntry("APPSMITH_ANOTHER_CLIENT_SECRET", MASK);
                    assertThat(map).containsEntry("APPSMITH_LDAP_BIND_PASSWORD", MASK);
                    assertThat(map).containsEntry("APPSMITH_MAIL_HOST", "smtp.example.com");
                    assertThat(map).containsEntry("APPSMITH_RECAPTCHA_SITE_KEY", "public-site-key");
                })
                .verifyComplete();
    }

    // === Derived connection info for the Configuration page (APP-15850, phase 2) ===
    //
    // Rather than showing (masked) DB/Redis URLs in editable fields, the admin settings
    // response carries derived, read-only connection info computed from the URLs the server
    // process actually runs with: "embedded" when the host is localhost/127.0.0.1 (the same
    // heuristic the container entrypoint uses to decide whether to start the embedded
    // services), otherwise the hostname(s) — never credentials.

    @Test
    public void getAllNonEmpty_embeddedDbAndRedis_reportsEmbeddedConnectionInfo() {
        Mockito.when(commonConfig.getDbUrl()).thenReturn("mongodb://appsmith:sekret@localhost:27017/appsmith");
        Mockito.when(commonConfig.getRedisUrl()).thenReturn("redis://:sekret@127.0.0.1:6379");
        Mockito.doReturn(Mono.just(Map.of("APPSMITH_INSTANCE_NAME", "x")))
                .when(envManager)
                .getAll();

        StepVerifier.create(envManager.getAllNonEmpty())
                .assertNext(map -> {
                    assertThat(map).containsEntry("APPSMITH_DB_CONNECTION_INFO", "embedded");
                    assertThat(map).containsEntry("APPSMITH_REDIS_CONNECTION_INFO", "embedded");
                    assertThat(map.values()).noneMatch(value -> value.contains("sekret"));
                })
                .verifyComplete();
    }

    @Test
    public void getAllNonEmpty_externalDbAndRedis_reportsHostsWithoutCredentials() {
        Mockito.when(commonConfig.getDbUrl())
                .thenReturn("mongodb+srv://appsmith:sekret@cluster0.abc123.mongodb.net/appsmith?retryWrites=true");
        Mockito.when(commonConfig.getRedisUrl()).thenReturn("redis://:sekret@redis.internal.example.com:6379");
        Mockito.doReturn(Mono.just(Map.of("APPSMITH_INSTANCE_NAME", "x")))
                .when(envManager)
                .getAll();

        StepVerifier.create(envManager.getAllNonEmpty())
                .assertNext(map -> {
                    assertThat(map).containsEntry("APPSMITH_DB_CONNECTION_INFO", "cluster0.abc123.mongodb.net");
                    assertThat(map).containsEntry("APPSMITH_REDIS_CONNECTION_INFO", "redis.internal.example.com");
                    assertThat(map.values()).noneMatch(value -> value.contains("sekret"));
                })
                .verifyComplete();
    }

    @Test
    public void getAllNonEmpty_multiHostReplicaSet_listsAllHosts() {
        Mockito.when(commonConfig.getDbUrl())
                .thenReturn("mongodb://user:sekret@mongo-a.example.com:27017,mongo-b.example.com:27017/appsmith"
                        + "?replicaSet=rs0");
        Mockito.when(commonConfig.getRedisUrl()).thenReturn("");
        Mockito.doReturn(Mono.just(Map.of("APPSMITH_INSTANCE_NAME", "x")))
                .when(envManager)
                .getAll();

        StepVerifier.create(envManager.getAllNonEmpty())
                .assertNext(map -> {
                    assertThat(map)
                            .containsEntry("APPSMITH_DB_CONNECTION_INFO", "mongo-a.example.com, mongo-b.example.com");
                    assertThat(map).doesNotContainKey("APPSMITH_REDIS_CONNECTION_INFO");
                })
                .verifyComplete();
    }

    @Test
    public void getAllNonEmpty_credentialsContainingDelimiters_neverLeakCredentialFragments() {
        // Non-conforming URLs (unencoded '/', '?', or '@' inside credentials) must never surface
        // credential fragments as hosts — the userinfo is stripped before the authority is cut.
        Mockito.when(commonConfig.getDbUrl())
                .thenReturn("mongodb://leak-user:pa/ss-sekret@db.example.com:27017/appsmith");
        Mockito.when(commonConfig.getRedisUrl()).thenReturn("redis://:qm?ss@sekret@redis.example.com:6379");
        Mockito.doReturn(Mono.just(Map.of("APPSMITH_INSTANCE_NAME", "x")))
                .when(envManager)
                .getAll();

        StepVerifier.create(envManager.getAllNonEmpty())
                .assertNext(map -> {
                    assertThat(map).containsEntry("APPSMITH_DB_CONNECTION_INFO", "db.example.com");
                    assertThat(map).containsEntry("APPSMITH_REDIS_CONNECTION_INFO", "redis.example.com");
                    assertThat(map.values()).noneMatch(value -> value.contains("sekret"));
                    assertThat(map.values()).noneMatch(value -> value.contains("leak-user"));
                })
                .verifyComplete();
    }

    @Test
    public void getAllNonEmpty_blankConnectionUrls_omitConnectionInfo() {
        Mockito.when(commonConfig.getDbUrl()).thenReturn("");
        Mockito.when(commonConfig.getRedisUrl()).thenReturn(null);
        Mockito.doReturn(Mono.just(Map.of("APPSMITH_INSTANCE_NAME", "x")))
                .when(envManager)
                .getAll();

        StepVerifier.create(envManager.getAllNonEmpty())
                .assertNext(map -> {
                    assertThat(map).doesNotContainKey("APPSMITH_DB_CONNECTION_INFO");
                    assertThat(map).doesNotContainKey("APPSMITH_REDIS_CONNECTION_INFO");
                })
                .verifyComplete();
    }

    @Test
    public void applyChanges_valueCarryingMask_isTreatedAsUnchanged(@TempDir Path tempDir) throws IOException {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_MAIL_HOST=old-host\nAPPSMITH_MAIL_PASSWORD='old-sekret'\n");
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());
        mockSuperUser();
        mockApplyChangesCollaborators();

        Map<String, String> changes = Map.of("APPSMITH_MAIL_PASSWORD", MASK, "APPSMITH_MAIL_HOST", "new-host");

        StepVerifier.create(envManager.applyChanges(changes, "http://localhost"))
                .verifyComplete();

        String written = Files.readString(envFile);
        assertThat(written).contains("old-sekret");
        assertThat(written).contains("new-host");
        assertThat(written).doesNotContain(MASK);
    }

    @Test
    public void applyChanges_nonSecretValueContainingMaskText_isSavedNormally(@TempDir Path tempDir)
            throws IOException {
        // The mask-means-unchanged rule applies only to secret-classified variables. Non-secret
        // values are returned raw, so the client never has a masked non-secret to echo back — a
        // literal "********" in one is user input and must be persisted, not silently dropped.
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_INSTANCE_NAME=old-name\n");
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());
        mockSuperUser();
        mockApplyChangesCollaborators();

        StepVerifier.create(envManager.applyChanges(
                        Map.of("APPSMITH_INSTANCE_NAME", "my ******** name"), "http://localhost"))
                .verifyComplete();

        String written = Files.readString(envFile);
        assertThat(written).contains("my ******** name");
        assertThat(written).doesNotContain("old-name");
    }

    @Test
    public void applyChanges_genuinelyNewSecretValue_isWritten(@TempDir Path tempDir) throws IOException {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_MAIL_PASSWORD='old-sekret'\n");
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());
        mockSuperUser();
        mockApplyChangesCollaborators();

        StepVerifier.create(envManager.applyChanges(
                        Map.of("APPSMITH_MAIL_PASSWORD", "brand-new-sekret"), "http://localhost"))
                .verifyComplete();

        String written = Files.readString(envFile);
        assertThat(written).contains("brand-new-sekret");
        assertThat(written).doesNotContain("old-sekret");
    }

    private void mockApplyChangesCollaborators() {
        Mockito.when(organizationService.updateOrganizationConfiguration(Mockito.anyString(), Mockito.any()))
                .thenReturn(Mono.just(new Organization()));
        Mockito.when(analyticsService.sendObjectEvent(Mockito.any(), Mockito.<User>any(), Mockito.anyMap()))
                .thenReturn(Mono.just(new User()));
    }

    @Test
    public void sendTestEmail_maskedCredentials_areResolvedFromStoredValues() {
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            mockSuperUser();
            Mockito.doReturn(Mono.just(Map.of("APPSMITH_MAIL_PASSWORD", "stored-sekret")))
                    .when(envManager)
                    .getAllWithoutAclCheck();

            TestEmailConfigRequestDTO dto = buildDto("127.0.0.1");
            dto.setUsername("typed-user");
            dto.setPassword(MASK);

            // The blocked host still fails the request downstream — what this test pins is that
            // the masked password was resolved to the stored value first, server-side. The
            // username is never masked, so it passes through untouched.
            StepVerifier.create(envManager.sendTestEmail(dto))
                    .expectErrorSatisfies(e -> assertThat(e.getMessage()).contains("Invalid SMTP configuration"))
                    .verify();

            Mockito.verify(envManager).getAllWithoutAclCheck();
            assertThat(dto.getUsername()).isEqualTo("typed-user");
            assertThat(dto.getPassword()).isEqualTo("stored-sekret");
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    public void sendTestEmail_typedCredentials_areNotReplaced() {
        RestrictedHostFilter.setSsrfFilterDisabledForTesting(false);
        try {
            mockSuperUser();

            TestEmailConfigRequestDTO dto = buildDto("127.0.0.1");
            dto.setUsername("typed-user");
            dto.setPassword("typed-pass");

            StepVerifier.create(envManager.sendTestEmail(dto))
                    .expectErrorSatisfies(e -> assertThat(e.getMessage()).contains("Invalid SMTP configuration"))
                    .verify();

            Mockito.verify(envManager, Mockito.never()).getAllWithoutAclCheck();
            assertThat(dto.getUsername()).isEqualTo("typed-user");
            assertThat(dto.getPassword()).isEqualTo("typed-pass");
        } finally {
            RestrictedHostFilter.resetSsrfFilterDisabledForTesting();
        }
    }

    @Test
    public void persistMcpInternalSecret_isWhitelistedAndAppended() {
        final String content = "APPSMITH_INSTANCE_NAME='third value'";

        StepVerifier.create(envManager.transformEnvContent(
                        content, Map.of("APPSMITH_MCP_INTERNAL_SECRET", "generated-secret")))
                .assertNext(value -> {
                    assertThat(value)
                            .containsExactly(
                                    "APPSMITH_INSTANCE_NAME='third value'",
                                    "APPSMITH_MCP_INTERNAL_SECRET=generated-secret");
                })
                .verifyComplete();
    }

    @Test
    public void persistMcpInternalSecret_emptyEnvFilePath_isNoOp() {
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn("");

        StepVerifier.create(envManager.persistMcpInternalSecret("generated-secret"))
                .verifyComplete();
    }

    @Test
    public void persistMcpInternalSecret_writesWithoutRestart(@TempDir Path tempDir) throws IOException {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_INSTANCE_NAME='third value'\n");
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());

        StepVerifier.create(envManager.persistMcpInternalSecret("generated-secret"))
                .verifyComplete();

        assertThat(Files.readString(envFile)).contains("APPSMITH_MCP_INTERNAL_SECRET=generated-secret");
        Mockito.verify(envManager, Mockito.never()).restartWithoutAclCheck();
    }

    @Test
    public void persistMcpInternalSecret_emptySecret_unsetsWithoutRestart(@TempDir Path tempDir) throws IOException {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_MCP_INTERNAL_SECRET=existing-secret\n");
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());

        StepVerifier.create(envManager.persistMcpInternalSecret("")).verifyComplete();

        assertThat(Files.readString(envFile)).doesNotContain("existing-secret");
        Mockito.verify(envManager, Mockito.never()).restartWithoutAclCheck();
    }

    @Test
    public void getOrCreateMcpInternalSecretOnFile_noEnvFilePath_returnsEmpty() {
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn("");

        StepVerifier.create(envManager.getOrCreateMcpInternalSecretOnFile())
                .expectNext("")
                .verifyComplete();

        Mockito.verify(envManager, Mockito.never()).persistMcpInternalSecret(Mockito.anyString());
    }

    @Test
    public void getOrCreateMcpInternalSecretOnFile_noSecretOnFile_writesAndReturnsIt(@TempDir Path tempDir)
            throws IOException {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_INSTANCE_NAME='third value'\n");
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());

        String secret = envManager.getOrCreateMcpInternalSecretOnFile().block();

        assertThat(secret).isNotBlank();
        assertThat(Files.readString(envFile))
                .contains("APPSMITH_MCP_INTERNAL_SECRET=" + secret)
                .contains("APPSMITH_INSTANCE_NAME='third value'");
    }

    @Test
    public void getOrCreateMcpInternalSecretOnFile_readBackDiffersFromWrittenSecret_clearsItAndReturnsEmpty(
            @TempDir Path tempDir) throws IOException {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_INSTANCE_NAME='third value'\n");
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());
        // The first read finds no secret. The read after the write finds a different value, as if the write failed
        // part way through the secret.
        Mockito.doReturn(Mono.just(Map.of()))
                .doReturn(Mono.just(Map.of("APPSMITH_MCP_INTERNAL_SECRET", "cut-off")))
                .when(envManager)
                .getAllWithoutAclCheck();

        StepVerifier.create(envManager.getOrCreateMcpInternalSecretOnFile())
                .expectNext("")
                .verifyComplete();

        Map<String, String> onFile = envManager.parseToMap(Files.readString(envFile));
        assertThat(onFile.get("APPSMITH_MCP_INTERNAL_SECRET")).isNullOrEmpty();
        assertThat(onFile.get("APPSMITH_INSTANCE_NAME")).isEqualTo("third value");
    }

    @Test
    public void getOrCreateMcpInternalSecretOnFile_secretOnFile_returnsItWithoutWriting(@TempDir Path tempDir)
            throws IOException {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_MCP_INTERNAL_SECRET=written-by-another-pod\n");
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());

        StepVerifier.create(envManager.getOrCreateMcpInternalSecretOnFile())
                .expectNext("written-by-another-pod")
                .verifyComplete();

        Mockito.verify(envManager, Mockito.never()).persistMcpInternalSecret(Mockito.anyString());
        assertThat(Files.readString(envFile)).isEqualTo("APPSMITH_MCP_INTERNAL_SECRET=written-by-another-pod\n");
    }

    @Test
    public void getOrCreateMcpInternalSecretOnFile_missingEnvFile_fails(@TempDir Path tempDir) {
        Mockito.when(commonConfig.getEnvFilePath())
                .thenReturn(tempDir.resolve("docker.env").toString());

        StepVerifier.create(envManager.getOrCreateMcpInternalSecretOnFile())
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(AppsmithException.class)
                        .hasMessage(AppsmithError.ENV_FILE_NOT_FOUND.getMessage()))
                .verify();
    }

    /**
     * Without the lock, a new secret is never written, because another pod could write a different one. A directory in
     * place of the lock file makes opening the lock fail on every machine, even when the tests run as root.
     */
    @Test
    public void getOrCreateMcpInternalSecretOnFile_lockUnavailable_doesNotWriteSecret(@TempDir Path tempDir)
            throws IOException {
        Path envFile = tempDir.resolve("docker.env");
        String original = "APPSMITH_INSTANCE_NAME='third value'\n";
        Files.writeString(envFile, original);
        Files.createDirectory(EnvFileLock.lockFileFor(envFile));
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());

        StepVerifier.create(envManager.getOrCreateMcpInternalSecretOnFile())
                .expectNext("")
                .verifyComplete();

        assertThat(Files.readString(envFile)).isEqualTo(original);
    }

    /**
     * Without the lock, the file is not read either, so a secret already on it is not returned. An unlocked read could
     * see another pod's write half done.
     */
    @Test
    public void getOrCreateMcpInternalSecretOnFile_lockUnavailableSecretOnFile_returnsEmpty(@TempDir Path tempDir)
            throws IOException {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_MCP_INTERNAL_SECRET=written-by-another-pod\n");
        Files.createDirectory(EnvFileLock.lockFileFor(envFile));
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());

        StepVerifier.create(envManager.getOrCreateMcpInternalSecretOnFile())
                .expectNext("")
                .verifyComplete();
    }

    /**
     * Another process holds the lock and is part way through writing the secret: the env file holds a cut-off secret
     * line. This process cannot open the lock file. The caller must not read the file during that write, so it returns
     * an empty secret, not the cut-off value.
     */
    @Test
    public void getOrCreateMcpInternalSecretOnFile_otherProcessMidWriteAndThisOneCannotLock_doesNotRead(
            @TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve("docker.env");
        String original = "APPSMITH_INSTANCE_NAME='third value'\n";
        String cutOff = "APPSMITH_MCP_INTERNAL_SECRET=secret-cut-o";
        String full = "APPSMITH_MCP_INTERNAL_SECRET=secret-cut-off-here-in-the-middle";
        Files.writeString(envFile, original);
        Path lockFile = EnvFileLock.lockFileFor(envFile);
        Files.createFile(lockFile);
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());

        Process child = startLockHolder("partial", envFile, 3_000, cutOff, full);
        try {
            // The child already holds its lock. A read-only lock file now refuses this process's open for writing.
            assertThat(lockFile.toFile().setWritable(false, false)).isTrue();
            Assumptions.assumeFalse(Files.isWritable(lockFile), "Running as root: file permissions are not enforced");
            // The child is paused part way through its write.
            assertThat(Files.readString(envFile)).isEqualTo(original + cutOff);

            StepVerifier.create(envManager.getOrCreateMcpInternalSecretOnFile())
                    .expectNext("")
                    .verifyComplete();

            // The call finished before the child completed its write, so it ran during the write.
            assertThat(child.isAlive()).isTrue();
            assertThat(Files.readString(envFile)).isEqualTo(original + cutOff);

            assertThat(child.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).isZero();
            assertThat(Files.readString(envFile)).isEqualTo(original + full + "\n");
        } finally {
            child.destroyForcibly();
            lockFile.toFile().setWritable(true);
        }
    }

    /**
     * Another process (a second pod) holds the lock while it writes its secret. This caller must wait, then use that
     * secret. Without the lock, it would read the empty file, write its own secret, and lose it to the other write.
     */
    @Test
    public void getOrCreateMcpInternalSecretOnFile_otherProcessWritingSecret_usesItsSecret(@TempDir Path tempDir)
            throws Exception {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_INSTANCE_NAME='third value'\n");
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());

        Process child = startLockHolder("append", envFile, 1500, "APPSMITH_MCP_INTERNAL_SECRET=from-other-process");
        try {
            String secret = envManager.getOrCreateMcpInternalSecretOnFile().block(Duration.ofSeconds(30));

            assertThat(secret).isEqualTo("from-other-process");
            assertThat(child.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).isZero();
            assertThat(Files.readString(envFile))
                    .isEqualTo(
                            "APPSMITH_INSTANCE_NAME='third value'\nAPPSMITH_MCP_INTERNAL_SECRET=from-other-process\n");
        } finally {
            child.destroyForcibly();
        }
    }

    /** Another process holds the lock for longer than the wait. The caller gives up and writes nothing. */
    @Test
    public void getOrCreateMcpInternalSecretOnFile_otherProcessHoldsLockTooLong_doesNotWrite(@TempDir Path tempDir)
            throws Exception {
        Path envFile = tempDir.resolve("docker.env");
        String original = "APPSMITH_INSTANCE_NAME='third value'\n";
        Files.writeString(envFile, original);
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());
        ((EnvManagerCEImpl) envManager).setEnvFileLockWaitMillisForTesting(300);

        Process child = startLockHolder("hold", envFile, 20_000);
        try {
            StepVerifier.create(envManager.getOrCreateMcpInternalSecretOnFile())
                    .expectNext("")
                    .verifyComplete();

            assertThat(Files.readString(envFile)).isEqualTo(original);
        } finally {
            child.destroyForcibly();
        }
    }

    /**
     * An admin settings save waits for another process that is writing the env file, so neither change is lost.
     * Without the lock, the save would read the file before the other write and then overwrite it.
     */
    @Test
    public void applyChanges_otherProcessWritingEnvFile_keepsBothChanges(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_INSTANCE_NAME=old-name\n");
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());
        mockSuperUser();
        mockApplyChangesCollaborators();

        Process child = startLockHolder("append", envFile, 1500, "APPSMITH_MCP_INTERNAL_SECRET=from-other-process");
        try {
            StepVerifier.create(
                            envManager.applyChanges(Map.of("APPSMITH_INSTANCE_NAME", "new-name"), "http://localhost"))
                    .verifyComplete();

            assertThat(child.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(Files.readString(envFile))
                    .contains("APPSMITH_INSTANCE_NAME=new-name")
                    .contains("APPSMITH_MCP_INTERNAL_SECRET=from-other-process")
                    .doesNotContain("old-name");
        } finally {
            child.destroyForcibly();
        }
    }

    /** An admin settings save fails and changes nothing when another process holds the lock for the whole wait. */
    @Test
    public void applyChanges_otherProcessHoldsLockTooLong_failsWithoutWriting(@TempDir Path tempDir) throws Exception {
        Path envFile = tempDir.resolve("docker.env");
        String original = "APPSMITH_INSTANCE_NAME=old-name\n";
        Files.writeString(envFile, original);
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());
        mockSuperUser();
        mockApplyChangesCollaborators();
        ((EnvManagerCEImpl) envManager).setEnvFileLockWaitMillisForTesting(300);

        Process child = startLockHolder("hold", envFile, 20_000);
        try {
            StepVerifier.create(
                            envManager.applyChanges(Map.of("APPSMITH_INSTANCE_NAME", "new-name"), "http://localhost"))
                    .expectErrorSatisfies(error -> assertThat(error)
                            .isInstanceOf(AppsmithException.class)
                            .hasMessage(AppsmithError.IO_ERROR.getMessage(
                                    "Another process is writing the env file. Try again in a moment.")))
                    .verify();

            assertThat(Files.readString(envFile)).isEqualTo(original);
        } finally {
            child.destroyForcibly();
        }
    }

    /**
     * Clearing the secret (turning MCP off) while another process holds the lock for the whole wait leaves the file
     * unchanged. The error is logged, not returned, as for any other write failure on this path.
     */
    @Test
    public void persistMcpInternalSecret_otherProcessHoldsLockTooLong_leavesFileUnchanged(@TempDir Path tempDir)
            throws Exception {
        Path envFile = tempDir.resolve("docker.env");
        String original = "APPSMITH_MCP_INTERNAL_SECRET=existing-secret\n";
        Files.writeString(envFile, original);
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());
        ((EnvManagerCEImpl) envManager).setEnvFileLockWaitMillisForTesting(300);

        Process child = startLockHolder("hold", envFile, 20_000);
        try {
            StepVerifier.create(envManager.persistMcpInternalSecret("")).verifyComplete();

            assertThat(Files.readString(envFile)).isEqualTo(original);
        } finally {
            child.destroyForcibly();
        }
    }

    private static final String LOCK_UNAVAILABLE_MESSAGE =
            "Could not lock the env file, so it was not changed. Check the server logs.";

    /** When the lock cannot be opened, an admin settings save fails and changes nothing. */
    @Test
    public void applyChanges_lockUnavailable_failsWithoutWriting(@TempDir Path tempDir) throws IOException {
        Path envFile = tempDir.resolve("docker.env");
        String original = "APPSMITH_INSTANCE_NAME=old-name\n";
        Files.writeString(envFile, original);
        Files.createDirectory(EnvFileLock.lockFileFor(envFile));
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());
        mockSuperUser();
        mockApplyChangesCollaborators();

        StepVerifier.create(envManager.applyChanges(Map.of("APPSMITH_INSTANCE_NAME", "new-name"), "http://localhost"))
                .expectErrorSatisfies(error -> assertThat(error)
                        .isInstanceOf(AppsmithException.class)
                        .hasMessage(AppsmithError.IO_ERROR.getMessage(LOCK_UNAVAILABLE_MESSAGE)))
                .verify();

        assertThat(Files.readString(envFile)).isEqualTo(original);
    }

    /**
     * Pods can differ in lock access. Here another process holds the lock and writes the MCP secret, while this
     * process cannot open the lock file. The admin save must fail, not write without the lock, or it could overwrite
     * the other process's secret with a stale copy of the file.
     */
    @Test
    public void applyChanges_otherProcessHoldsLockAndThisOneCannotOpenIt_failsWithoutWriting(@TempDir Path tempDir)
            throws Exception {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_INSTANCE_NAME=old-name\n");
        Path lockFile = EnvFileLock.lockFileFor(envFile);
        Files.createFile(lockFile);
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());
        mockSuperUser();
        mockApplyChangesCollaborators();

        Process child = startLockHolder("append", envFile, 1500, "APPSMITH_MCP_INTERNAL_SECRET=from-other-process");
        try {
            // The child already holds its lock. A read-only lock file now refuses this process's open for writing.
            assertThat(lockFile.toFile().setWritable(false, false)).isTrue();
            Assumptions.assumeFalse(Files.isWritable(lockFile), "Running as root: file permissions are not enforced");

            StepVerifier.create(
                            envManager.applyChanges(Map.of("APPSMITH_INSTANCE_NAME", "new-name"), "http://localhost"))
                    .expectErrorSatisfies(error -> assertThat(error)
                            .isInstanceOf(AppsmithException.class)
                            .hasMessage(AppsmithError.IO_ERROR.getMessage(LOCK_UNAVAILABLE_MESSAGE)))
                    .verify();

            assertThat(child.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).isZero();
            assertThat(Files.readString(envFile))
                    .isEqualTo("APPSMITH_INSTANCE_NAME=old-name\nAPPSMITH_MCP_INTERNAL_SECRET=from-other-process\n");
        } finally {
            child.destroyForcibly();
            lockFile.toFile().setWritable(true);
        }
    }

    /** Starts {@link EnvFileLockChildProcess} in a new JVM and returns once it holds the lock. */
    private static Process startLockHolder(String mode, Path envFile, long millis, String... extraArgs)
            throws IOException {
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        List<String> command = new ArrayList<>(List.of(
                java,
                "-cp",
                System.getProperty("java.class.path"),
                EnvFileLockChildProcess.class.getName(),
                mode,
                envFile.toString(),
                Long.toString(millis)));
        command.addAll(List.of(extraArgs));
        Process child = new ProcessBuilder(command)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        BufferedReader out = new BufferedReader(new InputStreamReader(child.getInputStream(), StandardCharsets.UTF_8));
        String first = out.readLine();
        if (!EnvFileLockChildProcess.LOCKED.equals(first)) {
            child.destroyForcibly();
            throw new IllegalStateException("Child process did not take the lock. It printed: " + first);
        }
        return child;
    }

    /**
     * Several callers that start together with no secret on file must all get the same secret. Without the lock, each
     * would write its own value and the last write would win.
     */
    @Test
    public void getOrCreateMcpInternalSecretOnFile_concurrentCallers_allGetOneSecret(@TempDir Path tempDir)
            throws Exception {
        Path envFile = tempDir.resolve("docker.env");
        Files.writeString(envFile, "APPSMITH_INSTANCE_NAME='third value'\n");
        Mockito.when(commonConfig.getEnvFilePath()).thenReturn(envFile.toString());

        int callers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(callers);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<String>> results = new ArrayList<>();
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return envManager.getOrCreateMcpInternalSecretOnFile().block();
                }));
            }
            start.countDown();

            Set<String> secrets = new HashSet<>();
            for (Future<String> result : results) {
                secrets.add(result.get(30, TimeUnit.SECONDS));
            }

            assertThat(secrets).hasSize(1);
            String secret = secrets.iterator().next();
            assertThat(secret).isNotBlank();
            assertThat(Files.readString(envFile)).contains("APPSMITH_MCP_INTERNAL_SECRET=" + secret);
        } finally {
            pool.shutdownNow();
        }
    }
}
