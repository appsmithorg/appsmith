package com.appsmith.server.helpers;

import com.appsmith.server.domains.Application;
import com.appsmith.server.domains.AutoCommitConfig;
import com.appsmith.server.domains.GitArtifactMetadata;
import com.appsmith.server.exceptions.AppsmithError;
import com.appsmith.server.exceptions.AppsmithException;
import com.appsmith.util.WebClientUtils;
import mockwebserver3.MockResponse;
import mockwebserver3.MockWebServer;
import net.minidev.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import javax.net.ssl.SSLException;
import java.net.ConnectException;
import java.util.UUID;

import static com.appsmith.server.helpers.GitUtils.isArtifactConnectedToGit;
import static com.appsmith.server.helpers.GitUtils.isDefaultBranchedArtifact;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class GitUtilsTest {

    @Test
    void should_keepBitbucketWebHostAndProvider_when_usingNewSshHostname() {
        // Given
        String[] remotes = {
            "git@ssh.bitbucket.org:team/repo.git",
            "ssh://git@ssh.bitbucket.org/team/repo.git",
            "ssh://git@SSH.BITBUCKET.ORG:2222/team/repo.git"
        };

        for (String remote : remotes) {
            // When
            String browserUrl = GitUtils.convertSshUrlToBrowserSupportedUrl(remote);
            String provider = GitUtils.getGitProviderName(remote);

            // Then
            assertThat(browserUrl).isEqualTo("https://bitbucket.org/team/repo");
            assertThat(provider).isEqualTo("bitbucket");
        }
    }

    @ParameterizedTest
    @CsvSource({
        "git@example.com:org/repo.git, example.com",
        "ssh://git@example.com:2222/org/repo.git, example.com",
        "git@Git.Example.COM:org/repo.git, Git.Example.COM",
        "ssh://git@127.0.0.1:2222/org/repo.git, 127.0.0.1"
    })
    void should_returnHost_when_remoteUrlIsSsh(String remoteUrl, String expectedHost) {
        // Given: remoteUrl and expectedHost come from the CSV source

        // When
        String host = GitUtils.getSshHost(remoteUrl);

        // Then
        assertThat(host).isEqualTo(expectedHost);
    }

    @Test
    void should_throwInvalidGitConfiguration_when_remoteUrlIsNotSsh() {
        // Given
        String remoteUrl = "https://example.com/org/repo.git";

        // When
        Throwable error = catchThrowable(() -> GitUtils.getSshHost(remoteUrl));

        // Then
        assertThat(error)
                .isInstanceOf(AppsmithException.class)
                .hasMessage("Git configuration is invalid. Details: Remote URL is incorrect. Please add a URL in"
                        + " standard format. Example: git@example.com:username/reponame.git")
                .extracting(thrown -> ((AppsmithException) thrown).getAppErrorCode())
                .isEqualTo(AppsmithError.INVALID_GIT_CONFIGURATION.getAppErrorCode());
    }

    @Test
    public void convertSshUrlToBrowserSupportedUrl() {
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("git@example.test.net:user/test/tests/testRepo.git"))
                .isEqualTo("https://example.test.net/user/test/tests/testRepo");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("git@example.com:test/testRepo.git"))
                .isEqualTo("https://example.com/test/testRepo");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("git@example.org:test/testRepo.git"))
                .isEqualTo("https://example.org/test/testRepo");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("git@example.in:test/testRepo.git"))
                .isEqualTo("https://example.in/test/testRepo");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl(
                        "ssh://git@example.test.net/user/test/tests/testRepo.git"))
                .isEqualTo("https://example.test.net/user/test/tests/testRepo");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl(
                        "git@tim.tam.example.com:v3/sladeping/pyhe/SpaceJunk.git"))
                .isEqualTo("https://tim.tam.example.com/v3/sladeping/pyhe/SpaceJunk");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("git@tim.tam.example.com:v3/sladeping/pyhe/SpaceJunk"))
                .isEqualTo("https://tim.tam.example.com/v3/sladeping/pyhe/SpaceJunk");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl(
                        "ssh://git@tim.tam.example.com/v3/sladeping/pyhe/SpaceJunk.git"))
                .isEqualTo("https://tim.tam.example.com/v3/sladeping/pyhe/SpaceJunk");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl(
                        "ssh://git@tim.tam.example.com/v3/sladeping/pyhe/SpaceJunk"))
                .isEqualTo("https://tim.tam.example.com/v3/sladeping/pyhe/SpaceJunk");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("git@127.0.0.1:test/newRepo.git"))
                .isEqualTo("https://127.0.0.1/test/newRepo");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("git@localhost:test/newRepo.git"))
                .isEqualTo("https://localhost/test/newRepo");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("git@absolute.path.com:/test/newRepo.git"))
                .isEqualTo("https://absolute.path.com/test/newRepo");

        // Custom SSH port:
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl(
                        "ssh://git@example.test.net:1234/user/test/tests/testRepo.git"))
                .isEqualTo("https://example.test.net/user/test/tests/testRepo");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl(
                        "ssh://git@tim.tam.example.com:5678/v3/sladeping/pyhe/SpaceJunk.git"))
                .isEqualTo("https://tim.tam.example.com/v3/sladeping/pyhe/SpaceJunk");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl(
                        "ssh://git@tim.tam.example.com:9876/v3/sladeping/pyhe/SpaceJunk"))
                .isEqualTo("https://tim.tam.example.com/v3/sladeping/pyhe/SpaceJunk");

        // custom ssh username:
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("abc-xy@vs-ssh.visualstudio.com:v3/newJet/ai/zilla"))
                .isEqualTo("https://vs-ssh.visualstudio.com/v3/newJet/ai/zilla");

        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl(
                        "ssh://cust-om@vs-ssh.visualstudio.com:/v3/newJet/ai/zilla.git"))
                .isEqualTo("https://vs-ssh.visualstudio.com/v3/newJet/ai/zilla");

        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("ssh://xy-ab@sub.domain.xy:/v3/xy-ab/path/path.git"))
                .isEqualTo("https://sub.domain.xy/v3/xy-ab/path/path");

        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("ssh://domain.xy:/path/path.git"))
                .isEqualTo("https://domain.xy/path/path");

        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("ssh://user@domain.com/repopath.git"))
                .isEqualTo("https://domain.com/repopath");

        // single-character ssh username:
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("a@example.com:user/repo.git"))
                .isEqualTo("https://example.com/user/repo");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("_@example.com:user/repo.git"))
                .isEqualTo("https://example.com/user/repo");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("ssh://a@example.com/user/repo.git"))
                .isEqualTo("https://example.com/user/repo");
        assertThat(GitUtils.convertSshUrlToBrowserSupportedUrl("ssh://u@example.com:2222/user/repo.git"))
                .isEqualTo("https://example.com/user/repo");

        AppsmithException exception = assertThrows(
                AppsmithException.class,
                () -> GitUtils.convertSshUrlToBrowserSupportedUrl(
                        "ssh://cust-om@vs-ssh.visualstudio.com:v3/newJet/ai/zilla.git"));
        assertThat(exception.getAppErrorCode()).isEqualTo(AppsmithError.INVALID_GIT_CONFIGURATION.getAppErrorCode());
    }

    @Test
    public void isRepoPrivate() throws Exception {
        // isRepoPrivate performs a live HTTP GET against the repo URL (2xx => public, otherwise/error => private).
        // Mock WebClientUtils.create so the request hits a local MockWebServer instead of reaching out to
        // github.com. The previous version asserted against real URLs, which made this test flaky whenever CI
        // could not reach GitHub within the 2s timeout (rate-limits, DNS blips) and the error path defaulted to
        // "private". WebClientUtils.create is mocked (rather than pointing straight at the server) because it wraps
        // every WebClient in an SSRF host filter that would block a loopback address.
        MockWebServer mockServer = new MockWebServer();
        mockServer.start();
        try (MockedStatic<WebClientUtils> webClientUtilsMock = Mockito.mockStatic(WebClientUtils.class)) {
            webClientUtilsMock
                    .when(() -> WebClientUtils.create(Mockito.anyString()))
                    .thenReturn(WebClient.create(mockServer.url("/").toString()));

            // A reachable repo that responds 2xx is treated as public.
            mockServer.enqueue(new MockResponse().setResponseCode(200));
            StepVerifier.create(GitUtils.isRepoPrivate("https://git.example.com/org/public-repo.git"))
                    .assertNext(isRepoPrivate -> assertThat(isRepoPrivate).isEqualTo(Boolean.FALSE))
                    .verifyComplete();

            // A repo that responds non-2xx (e.g. 404 because it requires auth) is treated as private.
            mockServer.enqueue(new MockResponse().setResponseCode(404));
            StepVerifier.create(GitUtils.isRepoPrivate("https://git.example.com/org/private-repo.git"))
                    .assertNext(isRepoPrivate -> assertThat(isRepoPrivate).isEqualTo(Boolean.TRUE))
                    .verifyComplete();
        } finally {
            mockServer.shutdown();
        }
    }

    /**
     * Verifies that when an HTTPS check fails due to an SSL error (e.g. self-signed certificate or custom domain without cert),
     * the private repo check falls back to HTTP and correctly recognizes a public repo returning 200 OK.
     */
    @Test
    public void isRepoPrivate_WhenHttpsFailsWithSslError_FallsBackToHttpAndSucceeds() throws Exception {
        MockWebServer mockServer = new MockWebServer();
        mockServer.start();
        try (MockedStatic<WebClientUtils> webClientUtilsMock = Mockito.mockStatic(WebClientUtils.class)) {
            // HTTPS fails with SSL handshake exception (e.g., self-signed cert or no SSL on host)
            webClientUtilsMock
                    .when(() -> WebClientUtils.create(Mockito.startsWith("https://")))
                    .thenReturn(WebClient.builder()
                            .filter((request, next) ->
                                    Mono.error(new SSLException("SSL handshake failed: self-signed certificate")))
                            .build());

            // HTTP fallback succeeds with 200 OK
            webClientUtilsMock
                    .when(() -> WebClientUtils.create(Mockito.startsWith("http://")))
                    .thenReturn(WebClient.create(mockServer.url("/").toString()));

            mockServer.enqueue(new MockResponse().setResponseCode(200));
            StepVerifier.create(GitUtils.isRepoPrivate("https://git.example.com/org/custom-domain-repo.git"))
                    .assertNext(isRepoPrivate -> assertThat(isRepoPrivate).isEqualTo(Boolean.FALSE))
                    .verifyComplete();
        } finally {
            mockServer.shutdown();
        }
    }

    /**
     * Verifies that when both HTTPS and HTTP fallback checks fail (e.g. connection refused or host unreachable),
     * the method defaults to treating the repository as private.
     */
    @Test
    public void isRepoPrivate_WhenBothHttpsAndHttpFail_ReturnsPrivate() {
        try (MockedStatic<WebClientUtils> webClientUtilsMock = Mockito.mockStatic(WebClientUtils.class)) {
            webClientUtilsMock
                    .when(() -> WebClientUtils.create(Mockito.anyString()))
                    .thenReturn(WebClient.builder()
                            .filter((request, next) -> Mono.error(new ConnectException("Connection refused")))
                            .build());

            StepVerifier.create(GitUtils.isRepoPrivate("https://git.example.com/org/unreachable-repo.git"))
                    .assertNext(isRepoPrivate -> assertThat(isRepoPrivate).isEqualTo(Boolean.TRUE))
                    .verifyComplete();
        }
    }

    /**
     * Verifies that empty or null repository URLs are safely handled and default to private without throwing exceptions.
     */
    @Test
    public void isRepoPrivate_WhenUrlIsEmptyOrNull_ReturnsPrivate() {
        StepVerifier.create(GitUtils.isRepoPrivate(""))
                .assertNext(isRepoPrivate -> assertThat(isRepoPrivate).isEqualTo(Boolean.TRUE))
                .verifyComplete();

        StepVerifier.create(GitUtils.isRepoPrivate(null))
                .assertNext(isRepoPrivate -> assertThat(isRepoPrivate).isEqualTo(Boolean.TRUE))
                .verifyComplete();
    }

    /**
     * Verifies that getRepoName correctly extracts the repository name from a valid Git SSH URL.
     */
    @Test
    public void getRepoName_WhenUrlIsValid_RepoNameReturned() {
        assertThat(GitUtils.getRepoName("git@example.test.net:user/test/tests/lakechope.git"))
                .isEqualTo("lakechope");
        assertThat(GitUtils.getRepoName("git@example.com:test/ParkMyrtlows.git"))
                .isEqualTo("ParkMyrtlows");
        assertThat(GitUtils.getRepoName("git@example.org:test/Lergaf_Wells.git"))
                .isEqualTo("Lergaf_Wells");
        assertThat(GitUtils.getRepoName("git@example.in:test/fort-cheporder.git"))
                .isEqualTo("fort-cheporder");
        assertThat(GitUtils.getRepoName("git@tim.tam.example.com:v3/sladeping/pyhe/SpaceJunk"))
                .isEqualTo("SpaceJunk");
        assertThat(GitUtils.getRepoName("git@examplelab-abcd.test.org:org_org/testNewRepo.git"))
                .isEqualTo("testNewRepo");

        assertThat(GitUtils.getRepoName("git@github.com:user/project.git")).isEqualTo("project");
        assertThat(GitUtils.getRepoName("git://a@b:c/d.git")).isEqualTo("d");
        assertThat(GitUtils.getRepoName("git@192.168.101.127:user/project.git")).isEqualTo("project");
        assertThat(GitUtils.getRepoName("ssh://user@host.xz:port/path/to/repo.git"))
                .isEqualTo("repo");
        assertThat(GitUtils.getRepoName("ssh://user@host.xz/path/to/repo.git")).isEqualTo("repo");
        assertThat(GitUtils.getRepoName("ssh://host.xz:port/path/to/repo.git")).isEqualTo("repo");
        assertThat(GitUtils.getRepoName("ssh://host.xz/path/to/repo.git")).isEqualTo("repo");
        assertThat(GitUtils.getRepoName("ssh://user@host.xz/path/to/repo.git")).isEqualTo("repo");
        assertThat(GitUtils.getRepoName("ssh://host.xz/path/to/repo.git")).isEqualTo("repo");
        assertThat(GitUtils.getRepoName("ssh://user@host.xz/~user/path/to/repo.git"))
                .isEqualTo("repo");
        assertThat(GitUtils.getRepoName("ssh://host.xz/~user/path/to/repo.git")).isEqualTo("repo");
        assertThat(GitUtils.getRepoName("ssh://user@host.xz/~/path/to/repo.git"))
                .isEqualTo("repo");
        assertThat(GitUtils.getRepoName("ssh://host.xz/~/path/to/repo.git")).isEqualTo("repo");
        assertThat(GitUtils.getRepoName("git@ssh.dev.azure.com:v3/something/other/thing.git"))
                .isEqualTo("thing");
        assertThat(GitUtils.getRepoName("git@ssh.dev.azure.com:v3/something/other/(thing).git"))
                .isEqualTo("(thing)");
        assertThat(GitUtils.getRepoName("git@ssh.dev.azure.com:v3/(((something)/(other)/(thing).git"))
                .isEqualTo("(thing)");
        assertThat(GitUtils.getRepoName("git@abcd.org:org__v3/(((something)/(other)/(thing).git"))
                .isEqualTo("(thing)");
        assertThat(GitUtils.getRepoName("git@gitlab-abcd.test.org:org__org/repoName.git"))
                .isEqualTo("repoName");
        assertThat(GitUtils.getRepoName("git@gitlab__abcd.test.org:org__org/repoName.git"))
                .isEqualTo("repoName");
        assertThat(GitUtils.getRepoName("git@ssh.dev.azure.com:v3/something/with%20space%20(some)/geo-mantis"))
                .isEqualTo("geo-mantis");
        assertThat(GitUtils.getRepoName("git@ssh.dev.azure.com:v3/something/with%20space%20some/geo-mantis"))
                .isEqualTo("geo-mantis");
        assertThat(GitUtils.getRepoName("user@host.xz:path/to/repo.git")).isEqualTo("repo");
        assertThat(GitUtils.getRepoName("org-987654321@github.com:org_name/repository_name.git"))
                .isEqualTo("repository_name");

        // custom ssh username:
        assertThat(GitUtils.getRepoName("custom@vs-ssh.visualstudio.com:v3/newJet/ai/zilla"))
                .isEqualTo("zilla");

        assertThat(GitUtils.getRepoName("ssh://custom@vs-ssh.visualstudio.com:/v3/newJet/ai/zilla"))
                .isEqualTo("zilla");

        assertThat(GitUtils.getRepoName("ssh://xy-ab@sub.domain.xy:/v3/xy-ab/path/path.git"))
                .isEqualTo("path");

        assertThat(GitUtils.getRepoName("ssh://domain.xy:/path/path.git")).isEqualTo("path");
    }

    @Test
    public void getRepoName_WhenURLIsInvalid_ThrowsException() {
        String[] invalidUrls = {
            "https://github.com/user/project.git",
            "http://github.com/user/project.git",
            "https://192.168.101.127/user/project.git",
            "http://192.168.101.127/user/project.git",
            "git@ssh.dev.azure.(com):v3/(((something)/(other)/(thing).git",
            "http://host.xz/path/to/repo.git/",
            "https://host.xz/path/to/repo.git/",
            "/path/to/repo.git/",
            "path/to/repo.git/",
            "~/path/to/repo.git",
            "file:///path/to/repo.git/",
            "file://~/path/to/repo.git/",
            "host.xz:/path/to/repo.git/",
            "host.xz:~user/path/to/repo.git/",
            "host.xz:path/to/repo.git",
            "rsync://host.xz/path/to/repo.git/",
            "git@example.com:test/.",
            "git@example.com:test/..",
            "git@example.com:test/..git",
            "git@example.com:test/...git"
        };

        for (String url : invalidUrls) {
            assertThrows(AppsmithException.class, () -> GitUtils.getRepoName(url), url + " is not invalid");
        }
    }

    @Test
    public void getGitProviderName() {
        assertThat(GitUtils.getGitProviderName("git@example.test.net:user/test/tests/testRepo.git"))
                .isEqualTo("example");
        assertThat(GitUtils.getGitProviderName("git@example.com:test/testRepo.git"))
                .isEqualTo("example");
        assertThat(GitUtils.getGitProviderName("git@example.org:test/testRepo.git"))
                .isEqualTo("example");
        assertThat(GitUtils.getGitProviderName("git@example.in:test/testRepo.git"))
                .isEqualTo("example");
    }

    @Test
    public void testIsApplicationConnectedToGit_Connected() {
        // Create a mock Application with connected Git metadata
        Application connectedApplication = new Application();
        GitArtifactMetadata gitMetadata = new GitArtifactMetadata();
        gitMetadata.setRemoteUrl("https://git.example.com/repo.git");
        gitMetadata.setDefaultApplicationId(UUID.randomUUID().toString());
        connectedApplication.setGitApplicationMetadata(gitMetadata);

        assertTrue(isArtifactConnectedToGit(connectedApplication.getGitArtifactMetadata()));
    }

    @Test
    public void testIsApplicationConnectedToGit_NotConnected_NullMetadata() {
        // Create a mock Application with null Git metadata
        Application notConnectedApplication = new Application();

        assertFalse(isArtifactConnectedToGit(notConnectedApplication.getGitArtifactMetadata()));
    }

    @Test
    public void testIsApplicationConnectedToGit_NotConnected_NullDefaultApplicationId() {
        // Create a mock Application with Git metadata and null defaultApplicationId
        Application notConnectedApplication = new Application();
        GitArtifactMetadata gitMetadata = new GitArtifactMetadata();
        gitMetadata.setRemoteUrl("https://git.example.com/repo.git");
        notConnectedApplication.setGitApplicationMetadata(gitMetadata);

        assertFalse(isArtifactConnectedToGit(notConnectedApplication.getGitArtifactMetadata()));
    }

    @Test
    public void testIsApplicationConnectedToGit_NotConnected_NullRemoteUrl() {
        // Create a mock Application with Git metadata and null remoteUrl
        Application notConnectedApplication = new Application();
        GitArtifactMetadata gitMetadata = new GitArtifactMetadata();
        gitMetadata.setDefaultApplicationId(UUID.randomUUID().toString());
        notConnectedApplication.setGitApplicationMetadata(gitMetadata);

        assertFalse(isArtifactConnectedToGit(notConnectedApplication.getGitArtifactMetadata()));
    }

    @Test
    public void testIsApplicationConnectedToGit_NotConnected_EmptyMetadata() {
        // Create a mock Application with empty Git metadata
        Application notConnectedApplication = new Application();
        GitArtifactMetadata gitMetadata = new GitArtifactMetadata();
        gitMetadata.setDefaultApplicationId("");
        gitMetadata.setRemoteUrl("");
        notConnectedApplication.setGitApplicationMetadata(gitMetadata);

        assertFalse(isArtifactConnectedToGit(notConnectedApplication.getGitArtifactMetadata()));
    }

    @Test
    public void testIsDefaultBranchedApplication_DefaultBranch() {
        // Create a mock Application with connected Git metadata and default branch
        Application defaultBranchApplication = new Application();
        GitArtifactMetadata metadata = new GitArtifactMetadata();
        metadata.setDefaultApplicationId(UUID.randomUUID().toString());
        metadata.setRemoteUrl("https://git.example.com/repo.git");
        metadata.setRefName("main");
        metadata.setDefaultBranchName("main");
        defaultBranchApplication.setGitApplicationMetadata(metadata);

        assertTrue(isDefaultBranchedArtifact(defaultBranchApplication.getGitArtifactMetadata()));
    }

    @Test
    public void testIsDefaultBranchedApplication_NotDefaultBranch() {
        // Create a mock Application with connected Git metadata and non-default branch
        Application nonDefaultBranchApplication = new Application();
        GitArtifactMetadata metadata = new GitArtifactMetadata();
        metadata.setDefaultApplicationId(UUID.randomUUID().toString());
        metadata.setRemoteUrl("https://git.example.com/repo.git");
        metadata.setRefName("feature-branch");
        metadata.setDefaultBranchName("main");
        nonDefaultBranchApplication.setGitApplicationMetadata(metadata);

        assertFalse(isDefaultBranchedArtifact(nonDefaultBranchApplication.getGitArtifactMetadata()));
    }

    @Test
    public void testIsDefaultBranchedApplication_NotConnected() {
        // Create a mock Application without connected Git metadata
        Application notConnectedApplication = new Application();

        assertFalse(isDefaultBranchedArtifact(notConnectedApplication.getGitArtifactMetadata()));
    }

    @Test
    public void testIsDefaultBranchedApplication_NullMetadata() {
        // Create a mock Application with null Git metadata
        Application nullMetadataApplication = new Application();
        nullMetadataApplication.setGitApplicationMetadata(null);

        assertFalse(isDefaultBranchedArtifact(nullMetadataApplication.getGitArtifactMetadata()));
    }

    @Test
    public void testIsDefaultBranchedApplication_NullBranchName() {
        // Create a mock Application with connected Git metadata and null branch name
        Application nullBranchNameApplication = new Application();
        GitArtifactMetadata metadata = new GitArtifactMetadata();
        metadata.setDefaultApplicationId(UUID.randomUUID().toString());
        metadata.setRemoteUrl("https://git.example.com/repo.git");
        metadata.setRefName(null);
        metadata.setDefaultBranchName("main");
        nullBranchNameApplication.setGitApplicationMetadata(metadata);

        assertFalse(isDefaultBranchedArtifact(nullBranchNameApplication.getGitArtifactMetadata()));
    }

    @Test
    public void testIsDefaultBranchedApplication_NullDefaultBranchName() {
        // Create a mock Application with connected Git metadata and null default branch name
        Application nullDefaultBranchNameApplication = new Application();
        GitArtifactMetadata metadata = new GitArtifactMetadata();
        metadata.setDefaultApplicationId(UUID.randomUUID().toString());
        metadata.setRemoteUrl("https://git.example.com/repo.git");
        metadata.setRefName("main");
        metadata.setDefaultBranchName(null);
        nullDefaultBranchNameApplication.setGitApplicationMetadata(metadata);

        assertFalse(isDefaultBranchedArtifact(nullDefaultBranchNameApplication.getGitArtifactMetadata()));
    }

    @Test
    public void isMigrationRequired() {
        int latestDslVersion = 87;
        JSONObject jsonObject = new JSONObject();

        // if the version is not present in dsl, migration should be required
        assertThat(GitUtils.isMigrationRequired(jsonObject, latestDslVersion)).isTrue();

        jsonObject.put("version", 86);
        // version less than latest, migration should be required
        assertThat(GitUtils.isMigrationRequired(jsonObject, latestDslVersion)).isTrue();

        jsonObject.put("version", 87);
        // version same as latest, migration should not be required
        assertThat(GitUtils.isMigrationRequired(jsonObject, latestDslVersion)).isFalse();

        jsonObject.put("version", 88);
        // version greater than latest, migration should not be required
        assertThat(GitUtils.isMigrationRequired(jsonObject, latestDslVersion)).isFalse();
    }

    @Test
    public void isAutoCommitEnabled() {
        GitArtifactMetadata metadata = new GitArtifactMetadata();
        // should be true when auto commit config is null
        assertThat(GitUtils.isAutoCommitEnabled(metadata)).isTrue();

        metadata.setAutoCommitConfig(new AutoCommitConfig());
        // should be true when auto commit config has enabled=null
        assertThat(GitUtils.isAutoCommitEnabled(metadata)).isTrue();

        metadata.getAutoCommitConfig().setEnabled(true);
        // should be true when auto commit config has enabled=true
        assertThat(GitUtils.isAutoCommitEnabled(metadata)).isTrue();

        metadata.getAutoCommitConfig().setEnabled(false);
        // should be true when auto commit config has enabled=false
        assertThat(GitUtils.isAutoCommitEnabled(metadata)).isFalse();
    }
}
