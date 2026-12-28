package com.mnemosyne.app.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

record MacTransport(SandboxProfile profile) {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final int MAX_RESPONSE = 4 * 1024 * 1024;

  List<String> command() throws IOException {
    String script;
    try (var stream = MacTransport.class.getResourceAsStream("/sandbox-macos.py")) {
      if (stream == null) throw new IOException("Missing macOS host helper");
      script = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
    }
    if (profile.host() == null) return List.of("/usr/bin/python3", "-I", "-c", script);
    return List.of(
        "ssh",
        "-Ta",
        "-F",
        "/dev/null",
        "-oBatchMode=yes",
        "-oIdentitiesOnly=yes",
        "-oStrictHostKeyChecking=yes",
        "-oConnectTimeout=20",
        "-i",
        profile.key(),
        "-p",
        String.valueOf(profile.port()),
        profile.user() + "@" + profile.host(),
        "/usr/bin/python3 -I -c '" + script.replace("'", "'\\''") + "'");
  }

  JsonNode call(String action, Object data) throws Exception {
    if (profile.host() != null) {
      var key = Path.of(profile.key());
      if (!Files.isRegularFile(key) || !Files.isReadable(key) || Files.size(key) == 0)
        throw new IllegalArgumentException("Set key to a readable Mac SSH identity");
    }
    var request =
        Map.of(
            "action",
            action,
            "mac",
            profile.macos(),
            "owner",
            profile.owner(),
            "maxVMs",
            profile.limits().maxVMs(),
            "data",
            data);
    var builder = new ProcessBuilder(command()).redirectError(ProcessBuilder.Redirect.INHERIT);
    try (var transport = new GuestTransport()) {
      var process = transport.start(builder);
      var exchange = new FutureTask<>(() -> exchange(process, request));
      var worker = new Thread(exchange, "macos-host");
      worker.start();
      try {
        return exchange.get(90, TimeUnit.SECONDS);
      } catch (TimeoutException e) {
        throw new IOException("Mac did not respond. Check sandbox list before retrying", e);
      } catch (ExecutionException e) {
        throw new IOException(e.getCause().getMessage(), e.getCause());
      }
    }
  }

  private static JsonNode exchange(Process process, Object request) throws Exception {
    JSON.writeValue(process.getOutputStream(), request);
    byte[] response = process.getInputStream().readNBytes(MAX_RESPONSE + 1);
    if (response.length > MAX_RESPONSE) throw new IOException("Mac response too large");
    if (process.waitFor() != 0) throw new IOException("Check SSH access and Python 3 on the Mac");
    var result = JSON.readTree(response);
    if (result == null || !result.has("result")) {
      throw new IOException(
          result == null
              ? "Empty Mac response"
              : result.path("error").asText("Invalid Mac response"));
    }
    return result.get("result");
  }

  <T> T read(String action, Object data, Class<T> type) throws Exception {
    return JSON.treeToValue(call(action, data), type);
  }
}
