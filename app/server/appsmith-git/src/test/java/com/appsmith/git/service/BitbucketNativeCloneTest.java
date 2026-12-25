package com.appsmith.git.service;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class BitbucketNativeCloneTest {
    private static final String HOST_ADDRESS = "203.0.113.7";

    @TempDir
    Path tempDir;

    private String commit;

    @BeforeEach
    void setUp() throws Exception {
        try (Git git = Git.init()
                .setDirectory(tempDir.resolve("source").toFile())
                .setInitialBranch("main")
                .call()) {
            commit = git.commit()
                    .setAllowEmpty(true)
                    .setMessage("base")
                    .setAuthor("Test", "test@appsmith.com")
                    .setCommitter("Test", "test@appsmith.com")
                    .setSign(false)
                    .call()
                    .name();
        }
        Path ssh = Files.createDirectory(tempDir.resolve("bin")).resolve("ssh");
        Files.writeString(
                ssh,
                """
                #!/usr/bin/env bash
                if [[ "${1:-}" == "-G" ]]; then exit 0; fi
                printf '%s\n' "$@" > "$SSH_ARGS"
                exec git-upload-pack "$SOURCE_REPO"
                """);
        Files.setPosixFilePermissions(ssh, PosixFilePermissions.fromString("rwx------"));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "git@github.com:team/repo.git",
                "git@bitbucket.org:team/repo.git",
                "ssh://git@bitbucket.org:2222/team/repo.git"
            })
    void should_connectToGivenAddress_when_cloningWithNativeGit(String remote) throws Exception {
        // Given
        Path target = Files.createDirectory(tempDir.resolve("clone"));

        // When
        Process process = gitClone(remote, HOST_ADDRESS, target);

        // Then
        assertThat(process.exitValue()).as(output()).isZero();
        assertThat(Files.readAllLines(sshArgs())).contains("HostName=" + HOST_ADDRESS);
        try (Git git = Git.open(target.toFile())) {
            assertThat(git.getRepository().getConfig().getString("remote", "origin", "url"))
                    .isEqualTo(remote);
            assertThat(git.getRepository().resolve("refs/remotes/origin/main").name())
                    .isEqualTo(commit);
        }
    }

    @Test
    void should_failBeforeSsh_when_hostAddressIsEmpty() throws Exception {
        // Given
        Path target = Files.createDirectory(tempDir.resolve("clone"));

        // When
        Process process = gitClone("git@github.com:team/repo.git", "", target);

        // Then
        assertThat(process.exitValue()).as(output()).isNotZero();
        assertThat(sshArgs()).doesNotExist();
    }

    private Process gitClone(String remote, String hostAddress, Path target) throws Exception {
        Path script =
                Paths.get(getClass().getClassLoader().getResource("git.sh").toURI());
        ProcessBuilder builder = new ProcessBuilder(
                "bash",
                "-c",
                "source \"$1\"; git_clone test-key \"$2\" \"$3\" \"$4\" \"$5\"",
                "test",
                script.toString(),
                remote,
                hostAddress,
                target.toString(),
                tempDir + "/");
        builder.directory(tempDir.toFile());
        builder.environment().put("PATH", tempDir.resolve("bin") + ":" + System.getenv("PATH"));
        builder.environment().put("SSH_ARGS", sshArgs().toString());
        builder.environment().put("SOURCE_REPO", tempDir.resolve("source").toString());
        Process process = builder.redirectErrorStream(true)
                .redirectOutput(tempDir.resolve("output").toFile())
                .start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
        }
        assertThat(process.isAlive()).as("native clone still running").isFalse();
        return process;
    }

    private Path sshArgs() {
        return tempDir.resolve("ssh-args");
    }

    private String output() throws Exception {
        return Files.readString(tempDir.resolve("output"));
    }
}
