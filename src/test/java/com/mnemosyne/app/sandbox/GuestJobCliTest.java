package com.mnemosyne.app.sandbox;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Domain;

@Timeout(25)
class GuestJobCliTest {
  private static final String ID = SandboxCliTest.L.id();
  private static final String UNKNOWN = "a".repeat(32);
  private static final ObjectMapper JSON =
      new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

  @TempDir Path home;
  private Guest guest;
  private Domain domain;
  private Lease lease;
  private String identity = ID;
  private UnaryOperator<String> transport = UnaryOperator.identity();

  @BeforeEach
  void setup() throws Exception {
    var profile = SandboxProfile.load(Path.of(SandboxCliTest.FILE));
    long now = Instant.now().getEpochSecond();
    lease =
        new Lease(
            ID,
            profile.owner(),
            "job",
            profile.pool(),
            profile.network(),
            "debian-13",
            "192.0.2.10/24",
            1,
            1024,
            10,
            now - 10,
            now + 120,
            null);
    domain = mock(Domain.class);
    when(domain.isActive()).thenReturn(1);
    when(domain.isPersistent()).thenReturn(1);
    when(domain.getXMLDesc(anyInt()))
        .thenAnswer(
            call ->
                """
        <domain><name>%s</name><uuid>%s</uuid>%s
        <devices><interface><source network='%s'/></interface></devices></domain>
        """
                    .formatted(ID, lease.uuid(), lease.metadata(), profile.network()));
    guest =
        new Guest(
            profile.host(),
            profile.port(),
            profile.user(),
            profile.key(),
            profile.guestKey(),
            lease.ip(),
            ID,
            home,
            null);
    Files.writeString(home.resolve(ID + ".known_hosts"), "pin");
  }

  private List<String> localCommand(List<String> argv) throws Exception {
    var ssh = guest.pinnedCommand(argv);
    assertThat(ssh).contains("-oHostKeyAlias=" + ID, "-oStrictHostKeyChecking=yes");
    var script =
        """
        export HOME="$1"
        cd "$HOME" || exit 1
        cat() { [ "$1" = /etc/mnemosyne-id ] && echo "$identity"; }
        identity="$2"
        """;
    return List.of(
        "sh",
        "-c",
        script + transport.apply(ssh.get(ssh.size() - 1)),
        "guest",
        home.toString(),
        identity);
  }

  private record Reply(JsonNode output, List<JsonNode> errors) {}

  private Reply cli(int expected, String... args) throws Exception {
    var command = new ArrayList<>(List.of("-f", SandboxCliTest.FILE));
    command.addAll(List.of(args));
    var originalOut = System.out;
    var originalErr = System.err;
    var stdout = new ByteArrayOutputStream();
    var stderr = new ByteArrayOutputStream();
    try (var hypervisor = mockStatic(Hypervisor.class);
        var clients =
            mockConstruction(
                Guest.class,
                (client, context) ->
                    when(client.pinnedCommand(anyList()))
                        .thenAnswer(call -> localCommand(call.getArgument(0))));
        var out = new PrintStream(stdout, true, UTF_8);
        var err = new PrintStream(stderr, true, UTF_8)) {
      var connection = SandboxCliTest.connect(hypervisor);
      when(connection.domainLookupByUUIDString(lease.uuid())).thenReturn(domain);
      System.setOut(out);
      System.setErr(err);
      int status = SandboxCli.execute(command.toArray(String[]::new));
      assertThat(status).as("%s stderr: %s", args[0], stderr.toString(UTF_8)).isEqualTo(expected);
      verify(connection).close();
      verify(connection).domainLookupByUUIDString(lease.uuid());
    } finally {
      System.setOut(originalOut);
      System.setErr(originalErr);
    }
    var messages = new ArrayList<JsonNode>();
    for (var line : stderr.toString(UTF_8).lines().toList()) messages.add(JSON.readTree(line));
    return new Reply(stdout.size() == 0 ? null : JSON.readTree(stdout.toByteArray()), messages);
  }

  private String launch(String... args) throws Exception {
    var reply = cli(0, args);
    var result = reply.output();
    assertThat(result.path("id").asText()).isEqualTo(ID);
    assertThat(result.path("status").asText()).isEqualTo("started");
    assertThat(result.path("job").asText()).matches("[0-9a-f]{32}");
    assertThat(reply.errors()).hasSize(1);
    var event = reply.errors().get(0);
    assertThat(event.path("event").asText()).isEqualTo("starting");
    assertThat(event.get("id")).isEqualTo(result.get("id"));
    assertThat(event.get("job")).isEqualTo(result.get("job"));
    return result.get("job").asText();
  }

  private JsonNode read(int expected, String action, String job) throws Exception {
    var reply = cli(expected, action, ID, job);
    assertThat(reply.errors()).isEmpty();
    assertThat(reply.output().path("id").asText()).isEqualTo(ID);
    assertThat(reply.output().path("job").asText()).isEqualTo(job);
    return reply.output();
  }

  @Test
  void reconnectsForLiveLogsAndReplaysTheCompletedResultWithItsOwnExitCode() throws Exception {
    var script =
        """
        if read -r line; then exit 99; fi
        printf '%s\\n' "$@"
        while [ ! -f release ]; do sleep 0.05; done
        echo done >&2
        exit 17
        """;
    String literal = "spaces ' $(echo no) *\nsecond line";
    var job =
        launch(
            "job-start",
            ID,
            "--timeout",
            "20s",
            "--",
            "sh",
            "-c",
            script,
            "worker",
            "--help",
            "@file",
            "--",
            "",
            literal);
    try {
      var status = read(0, "job-status", job);
      assertThat(status.path("status").asText()).isEqualTo("running");
      assertThat(status.path("exitCode").isNull()).isTrue();
      assertThat(status.has("stdout")).isFalse();
      String expected = "--help\n@file\n--\n\n" + literal + "\n";
      assertLiveLogs(job, expected);
    } finally {
      Files.createFile(home.resolve("release"));
    }
    var result = read(17, "job-result", job);
    assertThat(result.path("status").asText()).isEqualTo("finished");
    assertThat(result.path("exitCode").asInt()).isEqualTo(17);
    assertThat(result.path("stderr").asText()).isEqualTo("done\n");
    assertThat(read(0, "job-logs", job)).isEqualTo(result);
    assertThat(read(17, "job-result", job)).isEqualTo(result);
    assertThat(read(0, "job-status", job).path("exitCode").asInt()).isEqualTo(17);
  }

  private void assertLiveLogs(String job, String expected) throws Exception {
    long end = System.nanoTime() + 5_000_000_000L;
    JsonNode logs;
    do {
      logs = read(0, "job-logs", job);
    } while (logs.path("stdout").asText().length() < expected.length() && System.nanoTime() < end);
    assertThat(logs.path("status").asText()).isEqualTo("running");
    assertThat(logs.path("stdout").asText()).isEqualTo(expected);
    assertThat(logs.path("stderr").asText()).isEmpty();
  }

  @Test
  void aQueryTimeoutLeavesTheJobAvailableForAnotherReader() throws Exception {
    var job =
        launch(
            "job-start",
            ID,
            "--",
            "sh",
            "-c",
            "while [ ! -f release ]; do sleep 0.05; done; echo done");
    try {
      var response = cli(1, "job-result", ID, job, "--timeout", "1s");
      assertThat(response.output()).isNull();
      assertThat(response.errors()).hasSize(1);
      assertThat(response.errors().get(0).path("error").asText()).isEqualTo("failed");
      assertThat(response.errors().get(0).path("message").asText())
          .containsIgnoringCase("timed out");
      assertThat(read(0, "job-status", job).get("status").asText()).isEqualTo("running");
    } finally {
      Files.createFile(home.resolve("release"));
    }
    assertThat(read(0, "job-result", job).get("stdout").asText()).isEqualTo("done\n");
  }

  @Test
  void checksLiveAndPersistentLeasesAgainBeforeReadingCompletedOutput() throws Exception {
    var job = launch("job-start", ID, "--", "echo", "done");
    assertThat(read(0, "job-result", job).get("stdout").asText()).isEqualTo("done\n");
    var changed =
        domain.getXMLDesc(0).replace(lease.metadata(), lease.withSession("different").metadata());
    when(domain.getXMLDesc(Domain.XMLFlags.INACTIVE)).thenReturn(changed);
    var response = cli(1, "job-logs", ID, job);
    assertThat(response.output()).isNull();
    assertThat(response.errors()).hasSize(1);
    assertThat(response.errors().get(0).path("message").asText()).contains("ownership changed");
    verify(domain, times(3)).free();
  }

  @Test
  void startingEventRecoversAJobAfterLosingTheAcknowledgement() throws Exception {
    transport = command -> "(" + command + ") >/dev/null || exit 1; exit 255";
    var reply = cli(1, "job-start", ID, "--", "sh", "-c", "echo once >> count; echo ok; exit 255");
    assertThat(reply.output()).isNull();
    assertThat(reply.errors()).hasSize(2);
    var event = reply.errors().get(0);
    assertThat(event.path("event").asText()).isEqualTo("starting");
    assertThat(reply.errors().get(1).path("message").asText()).contains("exit 255");
    transport = UnaryOperator.identity();
    var result = read(255, "job-result", event.path("job").asText());
    assertThat(result.path("stdout").asText()).isEqualTo("ok\n");
    assertThat(result.path("exitCode").asInt()).isEqualTo(255);
    assertThat(Files.readString(home.resolve("count"))).isEqualTo("once\n");
  }

  @Test
  void escapedBinaryOutputFromBothStreamsFitsTheEnvelopeAtTheBoundary() throws Exception {
    var job =
        launch(
            "job-start",
            ID,
            "--",
            "python3",
            "-c",
            "import os; os.write(1,bytes(65536)); os.write(2,bytes(65537))");
    var result = read(0, "job-result", job);
    assertThat(result.get("stdout").asText()).isEqualTo("\0".repeat(65536));
    assertThat(result.get("stderr")).isEqualTo(result.get("stdout"));
    assertThat(result.get("stdoutTruncated").asBoolean()).isFalse();
    assertThat(result.get("stderrTruncated").asBoolean()).isTrue();
  }

  @Test
  void timedOutJobDiffersFromCommandReturning124() throws Exception {
    var timed = launch("--timeout", "2s", "job-start", ID, "--", "sleep", "60");
    var exited = launch("job-start", ID, "--", "sh", "-c", "exit 124");
    assertThat(exited).isNotEqualTo(timed);
    var normal = read(124, "job-result", exited);
    assertThat(normal.path("status").asText()).isEqualTo("finished");
    assertThat(normal.path("exitCode").asInt()).isEqualTo(124);
    var timeout = read(124, "job-result", timed);
    assertThat(timeout.path("status").asText()).isEqualTo("timed_out");
    assertThat(timeout.path("exitCode").isNull()).isTrue();
  }

  @Test
  void missingPinAndStaleGuestIdentityDoNotRunThePayload() throws Exception {
    identity = "sb-" + "c".repeat(32);
    var stale = cli(1, "job-start", ID, "--", "touch", "launched");
    assertThat(stale.output()).isNull();
    assertThat(stale.errors()).hasSize(2);
    assertThat(stale.errors().get(1).path("message").asText()).contains("exit 125");
    Files.delete(home.resolve(ID + ".known_hosts"));
    var missing = cli(1, "job-start", ID, "--", "touch", "launched");
    assertThat(missing.errors()).hasSize(1);
    assertThat(missing.errors().get(0).path("message").asText())
        .contains("Missing guest SSH host key");
    assertThat(home).isEmptyDirectory();
  }

  @ParameterizedTest
  @ValueSource(strings = {"job-status", "job-logs", "job-result"})
  void unknownJobsAreInvalidRequestsAndDoNotCreateState(String action) throws Exception {
    var reply = cli(2, action, ID, UNKNOWN);
    assertThat(reply.output()).isNull();
    assertThat(reply.errors()).hasSize(1);
    assertThat(reply.errors().get(0).path("error").asText()).isEqualTo("invalid_request");
    assertThat(reply.errors().get(0).path("message").asText()).contains("Unknown job");
    assertThat(home.resolve(".local")).doesNotExist();
  }

  @ParameterizedTest
  @ValueSource(strings = {"job-start", "job-status", "job-logs", "job-result"})
  void reservedGuestsNeverReachSsh(String action) throws Exception {
    lease = lease.withSession("warm-test");
    transport =
        command -> {
          throw new AssertionError("Unexpected SSH connection");
        };
    var reply =
        action.equals("job-start") ? cli(1, action, ID, "--", "true") : cli(1, action, ID, UNKNOWN);
    assertThat(reply.output()).isNull();
    assertThat(reply.errors()).hasSize(1);
    assertThat(reply.errors().get(0).path("message").asText()).contains("acquire");
    verify(domain).free();
  }

  @ParameterizedTest
  @ValueSource(strings = {"stdout", "stderr"})
  void liveLogsRejectNonBooleanTruncationFlags(String stream) throws Exception {
    var logs =
        JSON.createObjectNode()
            .put("id", ID)
            .put("job", UNKNOWN)
            .put("status", "running")
            .putNull("exitCode")
            .put("stdout", "")
            .put("stderr", "")
            .put("stdoutTruncated", false)
            .put("stderrTruncated", false)
            .put(stream + "Truncated", "false");
    transport = command -> "printf '%s' '" + logs + "'";

    var reply = cli(1, "job-logs", ID, UNKNOWN);
    assertThat(reply.output()).isNull();
    assertThat(reply.errors()).hasSize(1);
    assertThat(reply.errors().get(0).path("message").asText())
        .isEqualTo("Invalid guest job response");
  }

  @Test
  void transportOutputMustBeBoundedAndCannotBecomeAFalseSuccess() throws Exception {
    transport = command -> "echo fixture >&2; printf '%1100000s' x";
    var large = cli(1, "job-status", ID, UNKNOWN);
    assertThat(large.output()).isNull();
    assertThat(large.errors().get(0).path("message").asText()).contains("too large");
    transport = command -> "echo fixture; exit 0";
    var malformed = cli(1, "job-result", ID, UNKNOWN);
    assertThat(malformed.output()).isNull();
    assertThat(malformed.errors().get(0).path("message").asText())
        .isEqualTo("Invalid guest job response");
  }
}
