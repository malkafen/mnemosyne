package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(15)
class GuestJobTest {
  @TempDir Path home;
  private final String id = SandboxCliTest.L.id();
  private final Duration budget = Duration.ofSeconds(8);

  private JsonNode invoke(GuestJob job, Duration limit) throws Exception {
    var builder =
        new ProcessBuilder(job.argv(limit, Instant.now().plusSeconds(60).getEpochSecond()));
    builder.environment().put("HOME", home.toString());
    builder.directory(home.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
    var process = builder.start();
    try {
      var result = new ObjectMapper().readTree(process.getInputStream());
      assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
      assertThat(process.exitValue()).isZero();
      assertThat(result.path("id").asText()).isEqualTo(id);
      assertThat(result.path("job").asText()).isEqualTo(job.job());
      return result;
    } finally {
      process.destroyForcibly();
    }
  }

  private JsonNode query(GuestJob job, String action) throws Exception {
    return invoke(new GuestJob(id, job.job(), action, List.of()), budget);
  }

  @Test
  void canReconnectForStatusLogsAndResultWithoutReinterpretingArguments() throws Exception {
    String value = "' $(echo no) --help @file";
    var job =
        GuestJob.start(
            id,
            List.of(
                "sh",
                "-c",
                "read line && exit 99; printf '%s' \"$1\"; while ! test -e ready; do sleep 0.03; done; echo error >&2; exit 17",
                "job",
                value));
    assertThat(invoke(job, budget).path("status").asText()).isEqualTo("started");
    try {
      assertThat(query(job, "status").path("status").asText()).isEqualTo("running");
      assertThat(query(job, "logs").path("stdout").asText()).isEqualTo(value);
    } finally {
      Files.createFile(home.resolve("ready"));
    }
    var result = query(job, "result");
    assertThat(result.path("status").asText()).isEqualTo("finished");
    assertThat(result.path("exitCode").asInt()).isEqualTo(17);
    assertThat(result.path("stderr").asText()).isEqualTo("error\n");
    assertThat(query(job, "status").path("exitCode").asInt()).isEqualTo(17);
    assertThat(new GuestJob(id, job.job(), "result", List.of()).report(reply(result)))
        .isEqualTo(17);
  }

  private SessionExec.Result reply(JsonNode result) {
    return new SessionExec.Result(id, null, 0, result.toString(), "", false, false, null);
  }

  @Test
  void drainsOutputBeyondTheStorageLimit() throws Exception {
    var job =
        GuestJob.start(
            id,
            List.of(
                "python3",
                "-c",
                "import sys; print('a'*300000); print('b'*300000,file=sys.stderr)"));
    invoke(job, budget);
    var result = query(job, "result");
    for (String stream : List.of("stdout", "stderr")) {
      assertThat(result.get(stream).asText()).hasSize(65536);
      assertThat(result.get(stream + "Truncated").asBoolean()).isTrue();
    }
    assertThat(result.get("exitCode").asInt()).isZero();
  }

  @Test
  void timeLimitEndsJobAndReturns124() throws Exception {
    var job = GuestJob.start(id, List.of("sh", "-c", "sleep 30"));
    invoke(job, Duration.ofMillis(300));
    var result = query(job, "result");
    assertThat(result.get("status").asText()).isEqualTo("timed_out");
    assertThat(new GuestJob(id, job.job(), "result", List.of()).report(reply(result)))
        .isEqualTo(124);
  }

  @Test
  void invalidJobAndUnexpectedRepliesAreRejected() throws Exception {
    try (var services = mockConstruction(SandboxService.class)) {
      assertThat(SandboxCli.execute("-f", SandboxCliTest.FILE, "job-start", id, "--")).isEqualTo(2);
      assertThat(SandboxCli.execute("-f", SandboxCliTest.FILE, "job-logs", id, "../other"))
          .isEqualTo(2);
      assertThat(
              SandboxCli.execute(
                  "-f", SandboxCliTest.FILE, "job-status", id, "a".repeat(32), "--", "true"))
          .isEqualTo(2);
      assertThat(services.constructed()).isEmpty();
    }
    var job = GuestJob.start(id, List.of("true"));
    assertThatThrownBy(() -> job.report(reply(new ObjectMapper().readTree("{}"))))
        .isInstanceOf(IOException.class);
  }
}
