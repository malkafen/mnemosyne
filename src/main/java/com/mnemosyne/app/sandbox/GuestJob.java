package com.mnemosyne.app.sandbox;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;

record GuestJob(String id, String job, String action, List<String> command) {

  private static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
          .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);

  GuestJob {
    Lease.uuid(id);
    if (!job.matches("[0-9a-f]{32}"))
      throw new IllegalArgumentException("Use the 32 lowercase hex digits returned by job-start");
  }

  static GuestJob start(String id, List<String> command) {
    return new GuestJob(id, UUID.randomUUID().toString().replace("-", ""), "start", command);
  }

  int run(SandboxCli cli) throws Exception {
    try (var service = cli.service(SandboxProfile.load(cli.file))) {
      var lease = service.store.runningGuest(id);
      var timeout = service.remaining(lease);
      var ssh = service.guest(lease).pinnedCommand(argv(timeout, lease.expires()));
      if (action.equals("start"))
        System.err.println(SandboxCli.json(Map.of("event", "starting", "id", id, "job", job)));
      var reply = SessionExec.capture(lease, ssh, service.remaining(lease), 1048576);
      return report(reply);
    }
  }

  List<String> argv(Duration timeout, long expires) throws IOException {
    try (var script = GuestJob.class.getResourceAsStream("/sandbox-job.py")) {
      if (script == null) throw new IOException("Missing sandbox job worker");
      var argv =
          new ArrayList<>(
              List.of(
                  "python3",
                  "-I",
                  "-c",
                  new String(script.readAllBytes(), StandardCharsets.UTF_8),
                  id,
                  job,
                  action,
                  String.valueOf(timeout.toMillis()),
                  String.valueOf(expires)));
      argv.addAll(command);
      return argv;
    }
  }

  int report(SessionExec.Result reply) throws IOException {
    if (reply.exitCode() == 3) throw new IllegalArgumentException("Unknown job on this sandbox");
    if (reply.exitCode() == 4) throw new IOException("Timed out waiting for job-result");
    if (reply.exitCode() != 0)
      throw new IOException("Cannot " + action + " guest job (exit " + reply.exitCode() + ")");
    if (reply.stdoutTruncated()) throw new IOException("Guest job response too large");
    JsonNode response;
    try {
      response = JSON.readTree(reply.stdout());
    } catch (IOException error) {
      throw new IOException("Invalid guest job response", error);
    }
    if (!valid(response)) throw new IOException("Invalid guest job response");
    SandboxCli.print(response);
    if (!action.equals("result")) return 0;
    return switch (response.path("status").textValue()) {
      case "finished" -> response.path("exitCode").intValue();
      case "timed_out" -> 124;
      default -> 1;
    };
  }

  private boolean valid(JsonNode response) {
    if (response == null
        || !id.equals(response.path("id").textValue())
        || !job.equals(response.path("job").textValue())) return false;
    var status = response.path("status").asText();
    var code = response.path("exitCode");
    if (!validState(status, code)) return false;
    if (!action.equals("logs") && !action.equals("result")) return response.size() == 4;
    return validLogs(response);
  }

  private static boolean validLogs(JsonNode response) {
    for (var stream : List.of("stdout", "stderr")) {
      var output = response.path(stream);
      if (!output.isTextual()
          || output.textValue().length() > 65536
          || !response.path(stream + "Truncated").isBoolean()) return false;
    }
    return response.size() == 8;
  }

  private boolean validState(String status, JsonNode code) {
    if (action.equals("start")) return status.equals("started") && code.isNull();
    return switch (status) {
      case "running" -> !action.equals("result") && code.isNull();
      case "finished" -> code.isInt() && code.intValue() >= 0 && code.intValue() <= 255;
      case "timed_out", "interrupted" -> code.isNull();
      default -> false;
    };
  }
}
