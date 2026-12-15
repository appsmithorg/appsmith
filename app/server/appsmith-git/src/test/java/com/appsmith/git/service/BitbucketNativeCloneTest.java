package com.appsmith.git.service;

import org.eclipse.jgit.api.Git;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class BitbucketNativeCloneTest {
    @Test
    void should_redirectOnlyLegacyBitbucketSsh_when_cloningWithNativeGit(@TempDir Path tempDir) throws Exception {
        // Given
        Path source = tempDir.resolve("source");
        String commit;
        try (Git git = Git.init()
                .setDirectory(source.toFile())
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
        Path bin = Files.createDirectory(tempDir.resolve("bin"));
        Path ssh = bin.resolve("ssh");
        Files.writeString(
                ssh,
                """
                #!/usr/bin/env bash
                if [[ "${1:-}" == "-G" ]]; then exit 0; fi
                printf '%s\n' "$@" > "$SSH_ARGS"
                exec git-upload-pack "$SOURCE_REPO"
                """);
        Files.setPosixFilePermissions(ssh, PosixFilePermissions.fromString("rwx------"));
        Path script =
                Paths.get(getClass().getClassLoader().getResource("git.sh").toURI());
        Map<String, Boolean> remotes = Map.of(
                "git@bitbucket.org:team/repo.git", true,
                "ssh://git@bitbucket.org:2222/team/repo.git", true,
                "git@BITBUCKET.ORG:team/repo.git", true,
                "git@ssh.bitbucket.org:team/repo.git", false,
                "git@altssh.bitbucket.org:team/repo.git", false,
                "git@bitbucket.org.example.com:team/repo.git", false,
                "git@github.com:team/repo.git", false);

        for (var entry : remotes.entrySet()) {
            Path target = Files.createTempDirectory(tempDir, "clone-");
            Path args = tempDir.resolve("ssh-args");
            Path output = tempDir.resolve("output");
            ProcessBuilder builder = new ProcessBuilder(
                    "bash",
                    "-c",
                    "source \"$1\"; git_clone test-key \"$2\" \"$3\" \"$4\"",
                    "test",
                    script.toString(),
                    entry.getKey(),
                    target.toString(),
                    tempDir + "/");
            builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
            builder.environment().put("SSH_ARGS", args.toString());
            builder.environment().put("SOURCE_REPO", source.toString());

            // When
            Process process = builder.redirectErrorStream(true)
                    .redirectOutput(output.toFile())
                    .start();
            boolean finished = process.waitFor(30, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
            }

            // Then
            assertThat(finished).as("native clone finished").isTrue();
            assertThat(process.exitValue()).as(Files.readString(output)).isZero();
            assertThat(Files.readString(args).contains("HostName=ssh.bitbucket.org"))
                    .as(entry.getKey())
                    .isEqualTo(entry.getValue());
            try (Git git = Git.open(target.toFile())) {
                assertThat(git.getRepository().getConfig().getString("remote", "origin", "url"))
                        .isEqualTo(entry.getKey());
                assertThat(git.getRepository()
                                .resolve("refs/remotes/origin/main")
                                .name())
                        .isEqualTo(commit);
            }
        }
    }
}
