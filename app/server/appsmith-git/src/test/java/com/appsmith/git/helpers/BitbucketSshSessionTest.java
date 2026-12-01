package com.appsmith.git.helpers;

import org.eclipse.jgit.api.Git;
import org.eclipse.jgit.errors.TransportException;
import org.eclipse.jgit.transport.SshConfigStore;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.util.FS;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class BitbucketSshSessionTest {
    private AppsmithSshdSessionFactory interceptLookup(SshConfigStore store) {
        return mock(
                AppsmithSshdSessionFactory.class,
                withSettings()
                        .spiedInstance(AppsmithSshdSessionFactory.withNoProxy("unused", "unused"))
                        .defaultAnswer(invocation -> {
                            if (invocation.getMethod().getName().equals("getDefaultKeys")) {
                                return java.util.List.of();
                            }
                            if (invocation.getMethod().getName().equals("createSshConfigStore")) {
                                return store;
                            }
                            return invocation.callRealMethod();
                        }));
    }

    @Test
    void should_redirectOnlyLegacyBitbucketHost_when_openingSshSession(@TempDir Path tempDir) throws Exception {
        // Given
        Map<String, String> remotes = Map.of(
                "git@bitbucket.org:team/repo.git", "ssh.bitbucket.org",
                "ssh://git@bitbucket.org:2222/team/repo.git", "ssh.bitbucket.org",
                "git@BITBUCKET.ORG:team/repo.git", "ssh.bitbucket.org",
                "git@ssh.bitbucket.org:team/repo.git", "ssh.bitbucket.org",
                "git@altssh.bitbucket.org:team/repo.git", "altssh.bitbucket.org",
                "git@bitbucket.org.example.com:team/repo.git", "bitbucket.org.example.com",
                "git@github.com:team/repo.git", "github.com");

        for (var entry : remotes.entrySet()) {
            URIish uri = new URIish(entry.getKey());
            var store = mock(SshConfigStore.class);
            when(store.lookup(anyString(), anyInt(), anyString()))
                    .thenThrow(new IllegalStateException("SSH lookup intercepted by test"));
            try (var factory = interceptLookup(store)) {
                factory.setHomeDirectory(tempDir.toFile());
                factory.setSshDirectory(tempDir.toFile());

                // When
                assertThatThrownBy(() -> factory.getSession(uri, null, FS.DETECTED, 1000))
                        .isInstanceOf(TransportException.class)
                        .hasMessageContaining("SSH lookup intercepted by test");

                // Then
                verify(store).lookup(entry.getValue(), uri.getPort(), "git");
                assertThat(uri.toString()).isEqualTo(entry.getKey());
            }
        }
    }

    @Test
    void should_preserveBranchesAndDirtyFiles_when_connectingCachedOrigin(@TempDir Path tempDir) throws Exception {
        // Given
        try (Git git = Git.init()
                .setDirectory(tempDir.toFile())
                .setInitialBranch("main")
                .call()) {
            Path file = tempDir.resolve("app.json");
            Files.writeString(file, "committed");
            git.add().addFilepattern("app.json").call();
            git.commit()
                    .setMessage("base")
                    .setAuthor("Test", "test@appsmith.com")
                    .setCommitter("Test", "test@appsmith.com")
                    .setSign(false)
                    .call();
            git.branchCreate().setName("staging").call();
            git.branchCreate().setName("production").call();
            git.checkout().setName("staging").call();
            Files.writeString(file, "local commit");
            git.add().addFilepattern("app.json").call();
            git.commit()
                    .setMessage("unpushed staging change")
                    .setAuthor("Test", "test@appsmith.com")
                    .setCommitter("Test", "test@appsmith.com")
                    .setSign(false)
                    .call();
            Files.writeString(file, "staged");
            git.add().addFilepattern("app.json").call();
            Files.writeString(file, "unstaged");
            Files.writeString(tempDir.resolve("untracked.json"), "untracked");
            var config = git.getRepository().getConfig();
            config.setString("remote", "origin", "url", "git@bitbucket.org:team/repo.git");
            config.save();
            String configBefore = config.toText();
            var refsBefore = git.branchList().call();
            var indexBefore = Files.readAllBytes(tempDir.resolve(".git/index"));
            var store = mock(SshConfigStore.class);
            when(store.lookup(anyString(), anyInt(), anyString()))
                    .thenThrow(new IllegalStateException("SSH lookup intercepted by test"));
            try (var factory = interceptLookup(store)) {
                factory.setHomeDirectory(tempDir.toFile());
                factory.setSshDirectory(tempDir.toFile());

                // When
                URIish origin = new URIish(config.getString("remote", "origin", "url"));
                assertThatThrownBy(() -> factory.getSession(origin, null, FS.DETECTED, 1000))
                        .isInstanceOf(TransportException.class)
                        .hasMessageContaining("SSH lookup intercepted by test");

                // Then
                verify(store).lookup("ssh.bitbucket.org", -1, "git");
                config.load();
                assertThat(config.toText()).isEqualTo(configBefore);
                assertThat(git.getRepository().getBranch()).isEqualTo("staging");
                assertThat(git.branchList().call()).usingRecursiveComparison().isEqualTo(refsBefore);
                assertThat(Files.readAllBytes(tempDir.resolve(".git/index"))).isEqualTo(indexBefore);
                assertThat(Files.readString(file)).isEqualTo("unstaged");
                assertThat(Files.readString(tempDir.resolve("untracked.json"))).isEqualTo("untracked");
            }
        }
    }
}
