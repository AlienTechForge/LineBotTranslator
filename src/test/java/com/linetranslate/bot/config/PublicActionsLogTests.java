package com.linetranslate.bot.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.yaml.snakeyaml.Yaml;

/**
 * The repository is public and so is everything its workflows print. These tests run the real operations
 * steps against a fake {@code docker} whose logs carry synthetic markers, and look for the markers.
 */
@DisabledOnOs(OS.WINDOWS)
class PublicActionsLogTests {

    private static final Path WORKFLOWS = Path.of(".github", "workflows");
    private static final String MARKER = "synthetic-marker";

    /** One line per source: bot console, bot file, image-translator, a traceback and a workflow command. */
    private static final String RAW_LOG = """
            2026-12-22 10:00:00 \u001b[31mERROR\u001b[0;39m - reply failed: status=401, failure=IOException<-LineApiException token=synthetic-marker-1
            2026-12-22 10:00:01.123 ERROR 7 --- [webhook-1] c.l.bot.Service : text=synthetic-marker-2 mongodb://synthetic-marker-3@db
            [image-translator] 2026-12-22 10:00:02,456 WARNING lab.policy stage=policy mode A failed: ModeError synthetic-marker-4
            [image-translator] anthropic.AuthenticationError: key synthetic-marker-5 HTTP 503
            ::notice::synthetic-marker-6
            """;

    @TempDir
    Path sandbox;

    @Test
    void aFailedDeployReportsCodesAndKeepsTheRawLogPrivateOnTheHost() throws Exception {
        Path rawLog = sandbox.resolve("state/last-failed-deploy.log");
        Result result = run(List.of("bash", "scripts/deploy.sh"), Map.of(
                "IMAGE", "example.invalid/bot:test",
                "HEALTH_TIMEOUT_SECONDS", "10",
                "OCR_ENABLED", "false",
                "VALIDATE_OPENROUTER_REMOTE", "false",
                "LINE_BOT_CHANNEL_TOKEN", "t", "LINE_BOT_CHANNEL_SECRET", "s",
                "MONGODB_URI", "u", "MONGODB_DATABASE", "d", "OPEN_ROUTE_API_KEY", "k",
                "DEPLOY_FAILURE_LOG", rawLog.toString()));

        assertThat(result.exitCode()).isEqualTo(1);
        assertSummaryOnly(result.output());
        assertThat(Files.readString(rawLog)).contains(MARKER);
        assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(rawLog))).isEqualTo("rw-------");
    }

    @Test
    void theDiagnosticsWorkflowPrintsASummary() throws Exception {
        Result result = run(List.of("bash", "-c", step("diagnostics.yml", "Summarize the application logs")),
                Map.of("CONTAINER_NAME", "bot", "SINCE", "2h"));

        assertThat(result.exitCode()).as(result.output()).isZero();
        assertSummaryOnly(result.output());
    }

    @Test
    void theMinioRepairWorkflowPrintsASummaryWhenTheApplicationDoesNotRecover() throws Exception {
        Result result = run(List.of("bash", "-eo", "pipefail", "-c",
                step("repair-minio-access.yml", "Confirm application recovers")), Map.of());

        assertThat(result.exitCode()).isEqualTo(1);
        assertSummaryOnly(result.output());
    }

    @Test
    void productionContainerLogsAreNeverPrintedDirectly() throws IOException {
        try (Stream<Path> files = Stream.concat(Files.list(WORKFLOWS), Files.list(Path.of("scripts")))) {
            for (Path file : files.toList()) {
                for (String line : Files.readAllLines(file)) {
                    if (line.contains("docker logs ") && !line.strip().startsWith("#")
                            // The CI test container on a GitHub-hosted runner holds no production data.
                            && !line.contains("linebot-ci-minio")) {
                        assertThat(line).as(file.toString())
                                .containsAnyOf("| bash scripts/summarize-container-logs.sh", "> \"$raw_log\" 2>&1");
                    }
                }
            }
        }
    }

    private static void assertSummaryOnly(String output) {
        assertThat(output)
                .doesNotContain(MARKER)
                .contains("lines=5 errors=2 warnings=1", "failure=ModeError count=1",
                        "failure=AuthenticationError count=1", "failure=LineApiException count=1",
                        "http_status=401 count=1", "http_status=503 count=1");
    }

    @SuppressWarnings("unchecked")
    private static String step(String workflowFile, String name) throws IOException {
        Map<String, Object> workflow = new Yaml().load(Files.readString(WORKFLOWS.resolve(workflowFile)));
        return ((Map<String, Map<String, Object>>) workflow.get("jobs")).values().stream()
                .flatMap(job -> ((List<Map<String, Object>>) job.get("steps")).stream())
                .filter(step -> name.equals(step.get("name")))
                .map(step -> (String) step.get("run"))
                .findFirst().orElseThrow();
    }

    /** Runs {@code command} in the repository with a fake docker (always unhealthy) and an instant sleep. */
    private Result run(List<String> command, Map<String, String> environment) throws Exception {
        Path bin = Files.createDirectories(sandbox.resolve("bin"));
        Path log = Files.writeString(sandbox.resolve("raw.txt"), RAW_LOG);
        executable(bin.resolve("sleep"), "exit 0");
        executable(bin.resolve("docker"), """
                case "$1 $*" in
                    logs*|*tail\\ -n*|*Health.Log*Output*|*actuator*) cat '%s' ;;
                    container*) exit 1 ;;
                    *State.Running*) echo true ;;
                    *Health.Status*) echo unhealthy ;;
                esac
                """.formatted(log));

        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().putAll(environment);
        builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        Path output = sandbox.resolve("output.txt");
        Process process = builder.redirectOutput(output.toFile()).start();
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Result(process.exitValue(), Files.readString(output, StandardCharsets.UTF_8));
    }

    private static void executable(Path file, String body) throws IOException {
        Files.writeString(file, "#!/usr/bin/env bash\n" + body + "\n");
        assertThat(file.toFile().setExecutable(true)).isTrue();
    }

    private record Result(int exitCode, String output) {
    }
}
