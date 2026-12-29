package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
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
    return invoke(job, limit, Instant.now().plusSeconds(60).getEpochSecond());
  }

  private ProcessBuilder command(GuestJob job, Duration limit, long expires) throws Exception {
    var guest =
        new Guest(
            "hv.example.com",
            22,
            "deploy",
            "/keys/hv",
            "/keys/guest",
            "192.0.2.10",
            id,
            home,
            null);
    var command = guest.remoteCommand(job.argv(limit, expires));
    var builder =
        new ProcessBuilder("sh", "-c", "umask 0022; cat() { echo " + id + "; }; " + command);
    builder.environment().put("HOME", home.toString());
    builder.directory(home.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT);
    return builder;
  }

  private JsonNode invoke(GuestJob job, Duration limit, long expires) throws Exception {
    var reply = Files.createTempFile(home, "reply-", ".json").toFile();
    var process = command(job, limit, expires).redirectOutput(reply).start();
    try {
      assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
      assertThat(process.exitValue()).isZero();
      var result = new ObjectMapper().readTree(reply);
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

  private Path state(GuestJob job) {
    return home.resolve(".local/state/mnemosyne").resolve(id).resolve(job.job());
  }

  @Test
  void timedOutQueryLeavesTheCommandRunningAndAnotherQueryCanCollectResults() throws Exception {
    var job =
        GuestJob.start(
            id, List.of("sh", "-c", "while ! test -e ready; do sleep 0.03; done; echo finished"));
    invoke(job, budget);
    var query = new GuestJob(id, job.job(), "result", List.of());
    var reader =
        command(query, Duration.ofMillis(200), Instant.now().plusSeconds(60).getEpochSecond())
            .start();
    try {
      assertThat(reader.waitFor(3, TimeUnit.SECONDS)).isTrue();
      assertThat(reader.exitValue()).isEqualTo(4);
      assertThat(query(job, "status").path("status").asText()).isEqualTo("running");
    } finally {
      reader.destroyForcibly();
      Files.createFile(home.resolve("ready"));
    }
    var result = query(job, "result");
    assertThat(result.path("stdout").asText()).isEqualTo("finished\n");
    assertThat(query(job, "result")).isEqualTo(result);
  }

  @Test
  void expiredLeaseDoesNotLaunchTheCommand() throws Exception {
    var job = GuestJob.start(id, List.of("touch", "launched"));
    invoke(job, budget, Instant.now().minusSeconds(5).getEpochSecond());
    assertThat(query(job, "result").path("status").asText()).isEqualTo("timed_out");
    assertThat(home.resolve("launched")).doesNotExist();
  }

  @Test
  void preservesCommandMaskAndKeepsWorkerStatePrivate() throws Exception {
    var job = GuestJob.start(id, List.of("touch", "file"));
    invoke(job, budget);
    assertThat(query(job, "result").path("exitCode").asInt()).isZero();
    assertThat(Files.getPosixFilePermissions(home.resolve("file")))
        .isEqualTo(PosixFilePermissions.fromString("rw-r--r--"));
    assertThat(Files.getPosixFilePermissions(state(job)))
        .isEqualTo(PosixFilePermissions.fromString("rwx------"));
    for (var file : List.of("stdout", "stderr", "lock", "result")) {
      assertThat(Files.getPosixFilePermissions(state(job).resolve(file)))
          .isEqualTo(PosixFilePermissions.fromString("rw-------"));
    }
  }

  @Test
  void distinguishesMissingAndNonExecutableCommandsAndTerminationBySignal() throws Exception {
    Files.writeString(home.resolve("blocked"), "");
    for (var sample :
        java.util.Map.of(
                List.of("./missing"),
                127,
                List.of("./blocked"),
                126,
                List.of("sh", "-c", "kill -TERM $$"),
                143)
            .entrySet()) {
      var job = GuestJob.start(id, sample.getKey());
      invoke(job, budget);
      var result = query(job, "result");
      assertThat(result.path("exitCode").asInt()).isEqualTo(sample.getValue());
      if (sample.getValue() != 143) assertThat(result.get("stderr").asText()).isNotBlank();
    }
  }

  @Test
  void separatesUnknownJobsFromInterruptedWorkersAndKeepsPartialLogs() throws Exception {
    var job = GuestJob.start(id, List.of("true"));
    var unknown =
        command(
                new GuestJob(id, job.job(), "status", List.of()),
                budget,
                Instant.now().plusSeconds(60).getEpochSecond())
            .start();
    assertThat(unknown.waitFor(3, TimeUnit.SECONDS)).isTrue();
    assertThat(unknown.exitValue()).isEqualTo(3);
    var path = Files.createDirectories(state(job));
    Files.createFile(path.resolve("lock"));
    Files.writeString(path.resolve("stdout"), "partial");
    Files.createFile(path.resolve("stderr"));
    Files.writeString(path.resolve("result.tmp"), "[");
    var result = query(job, "result");
    assertThat(result.path("status").asText()).isEqualTo("interrupted");
    assertThat(result.path("stdout").asText()).isEqualTo("partial");
    assertThat(result.path("exitCode").isNull()).isTrue();
  }

  @Test
  void truncatesBytesAcrossUtf8SequencesAndPreservesExactLimitAndEmptyArguments() throws Exception {
    var job =
        GuestJob.start(
            id,
            List.of(
                "python3",
                "-c",
                "import os,sys; assert sys.argv[1:]==['','--','@file']; os.write(1,b'a'*65535+b'\\xff'); os.write(2,b'b'*65535+'é'.encode())",
                "",
                "--",
                "@file"));
    invoke(job, budget);
    var result = query(job, "result");
    assertThat(result.path("exitCode").asInt()).isZero();
    assertThat(result.path("stdout").asText()).hasSize(65536).endsWith("\ufffd");
    assertThat(result.path("stdoutTruncated").asBoolean()).isFalse();
    assertThat(result.path("stderr").asText()).hasSize(65536).endsWith("\ufffd");
    assertThat(result.path("stderrTruncated").asBoolean()).isTrue();
    assertThat(Files.size(state(job).resolve("stderr"))).isEqualTo(65537);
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
