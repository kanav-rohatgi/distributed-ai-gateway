package com.ai.gateway_service.config;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** config-repo is committed to git, so passwords in it must come from environment variables. */
class ConfigRepoCredentialsTest {

    @Test
    void passwordsAreEnvironmentPlaceholders() throws IOException {
        int passwords = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(Path.of("..", "config-repo"), "*.yml")) {
            for (Path file : files) {
                for (String line : Files.readAllLines(file)) {
                    if (line.strip().startsWith("password:")) {
                        passwords++;
                        assertThat(line.strip()).as(file.toString()).matches("password: \\$\\{[A-Z_]+}");
                    }
                }
            }
        }
        assertThat(passwords).isPositive();
    }
}
