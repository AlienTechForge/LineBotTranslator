package com.linetranslate.bot.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

/**
 * Every account on the deployment host can read the command line of a running process. This test runs the
 * real {@code scripts/deploy.sh} against a fake {@code curl} that records what it was started with.
 */
@DisabledOnOs(OS.WINDOWS)
class DeployCommandLineTests {

    private static final String KEY = "synthetic-openrouter-key";

    @TempDir
    Path sandbox;

    @Test
    void theOpenRouterKeyReachesCurlOnStandardInputAndNeverOnItsCommandLine() throws Exception {
        Path bin = Files.createDirectories(sandbox.resolve("bin"));
        Path arguments = sandbox.resolve("curl-arguments.txt");
        Path input = sandbox.resolve("curl-input.txt");
        executable(bin.resolve("docker"), "exit 1");
        // The fake answers 401, so the deployment stops before it touches docker.
        executable(bin.resolve("curl"),
                "printf '%s\\n' \"$@\" > '" + arguments + "'\ncat > '" + input + "'\nprintf 401");

        ProcessBuilder builder = new ProcessBuilder("bash", "scripts/deploy.sh").redirectErrorStream(true);
        builder.environment().putAll(Map.of(
                "IMAGE", "example.invalid/bot:test",
                "OCR_ENABLED", "false",
                "LINE_BOT_CHANNEL_TOKEN", "t", "LINE_BOT_CHANNEL_SECRET", "s",
                "MONGODB_URI", "u", "MONGODB_DATABASE", "d",
                "OPEN_ROUTE_API_KEY", KEY,
                "OPEN_ROUTE_API_URL", "https://openrouter.invalid/api/v1/"));
        builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        Path output = sandbox.resolve("output.txt");
        Process process = builder.redirectInput(new File("/dev/null")).redirectOutput(output.toFile()).start();

        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isEqualTo(1);
        assertThat(Files.readString(output))
                .contains("OpenRouter credential validation failed (HTTP 401)")
                .doesNotContain(KEY);
        assertThat(Files.readString(arguments))
                .contains("https://openrouter.invalid/api/v1/models?output_modalities=text")
                .doesNotContain(KEY);
        assertThat(Files.readString(input)).isEqualTo("Authorization: Bearer " + KEY + "\n");
    }

    private static void executable(Path file, String body) throws IOException {
        Files.writeString(file, "#!/usr/bin/env bash\n" + body + "\n");
        assertThat(file.toFile().setExecutable(true)).isTrue();
    }
}
