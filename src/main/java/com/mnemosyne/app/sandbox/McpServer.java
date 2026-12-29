package com.mnemosyne.app.sandbox;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.mnemosyne.app.config.Config;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/** One MCP stdio session. Requests run serially and EOF closes the session. */
final class McpServer {
  private static final ObjectMapper JSON =
      new ObjectMapper()
          .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
          .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
  private static final List<String> VERSIONS =
      List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");
  private final SandboxTools tools;
  private final String version;
  private boolean initialized;
  private boolean ready;

  McpServer(SandboxTools tools) throws Exception {
    this.tools = tools;
    version = new Config.PomVersionProvider().getVersion()[0].substring("mnemosyne ".length());
  }

  void serve(InputStream input, OutputStream output) throws IOException, InterruptedException {
    var reader = new BufferedInputStream(input);
    byte[] frame = new byte[256 * 1024];
    int size = 0;
    while (true) {
      int b = reader.read();
      if (b == -1) return;
      if (b != '\n') {
        if (size < frame.length) frame[size] = (byte) b;
        if (size <= frame.length) size++;
        continue;
      }
      var response =
          size > frame.length
              ? error(NullNode.instance, -32600, "Message exceeds 256 KiB")
              : decode(ByteBuffer.wrap(frame, 0, size));
      if (response != null) {
        output.write(JSON.writeValueAsBytes(response));
        output.write('\n');
        output.flush();
        // System.out reports broken pipes via checkError instead of throwing IOException.
        if (output instanceof PrintStream stream && stream.checkError())
          throw new IOException("MCP output closed");
      }
      size = 0;
    }
  }

  private Object decode(ByteBuffer frame) throws InterruptedException {
    JsonNode request;
    try {
      request = JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(frame).toString());
    } catch (IOException invalid) {
      return error(NullNode.instance, -32700, "Invalid JSON");
    }
    if (request.isMissingNode()) return error(NullNode.instance, -32700, "Invalid JSON");
    JsonNode id = request.get("id");
    String method = request.path("method").textValue();
    if (invalidRequest(request, method, id))
      return error(NullNode.instance, -32600, "Invalid request");
    JsonNode params = request.has("params") ? request.get("params") : JSON.createObjectNode();
    if (id == null) {
      if (initialized && method.equals("notifications/initialized") && params.isObject())
        ready = true;
      return null;
    }
    if (!params.isObject()) return error(id, -32602, "Expected an object for params");
    return dispatch(id, method, params);
  }

  private static boolean invalidRequest(JsonNode request, String method, JsonNode id) {
    return !"2.0".equals(request.path("jsonrpc").textValue())
        || method == null
        || request.has("result")
        || request.has("error")
        || (id != null && !id.isTextual() && !id.isIntegralNumber());
  }

  private Object dispatch(JsonNode id, String method, JsonNode params) throws InterruptedException {
    if (method.equals("ping")) return result(id, Map.of());
    if (method.equals("initialize")) return initialize(id, params);
    if (!ready) return error(id, -32002, "Initialize the session first");
    return switch (method) {
      case "tools/list" -> result(id, Map.of("tools", tools.catalog()));
      case "tools/call" -> call(id, params);
      default -> error(id, -32601, "Method not found");
    };
  }

  private Object initialize(JsonNode id, JsonNode params) {
    if (initialized) return error(id, -32600, "Session already initialized");
    var requested = params.path("protocolVersion").textValue();
    var client = params.path("clientInfo");
    if (requested == null
        || !params.path("capabilities").isObject()
        || !client.path("name").isTextual()
        || !client.path("version").isTextual())
      return error(id, -32602, "Provide protocolVersion, capabilities and clientInfo");
    initialized = true;
    return result(
        id,
        Map.of(
            "protocolVersion", VERSIONS.contains(requested) ? requested : VERSIONS.get(0),
            "capabilities", Map.of("tools", Map.of("listChanged", false)),
            "serverInfo", Map.of("name", "mnemosyne", "version", version)));
  }

  private Object call(JsonNode id, JsonNode params) throws InterruptedException {
    var tool = McpTool.named(params.path("name").textValue());
    var args = params.has("arguments") ? params.get("arguments") : JSON.createObjectNode();
    if (tool == null) return error(id, -32602, "Unknown sandbox tool");
    try {
      tool.validate(args);
      var value = tools.run(tool, args);
      boolean failure =
          value instanceof SessionExec.Result command
              && !Integer.valueOf(0).equals(command.exitCode());
      return content(id, SandboxCli.json(value), failure);
    } catch (IllegalArgumentException invalid) {
      return content(
          id, java.util.Objects.toString(invalid.getMessage(), "Invalid argument"), true);
    } catch (InterruptedException interrupted) {
      throw interrupted;
    } catch (Exception failure) {
      return content(id, "Sandbox operation failed. Check sandbox_list before retrying.", true);
    }
  }

  private static Object content(JsonNode id, String text, boolean failure) {
    return result(
        id, Map.of("content", List.of(Map.of("type", "text", "text", text)), "isError", failure));
  }

  private static Object result(JsonNode id, Object result) {
    return Map.of("jsonrpc", "2.0", "id", id, "result", result);
  }

  private static Object error(JsonNode id, int code, String message) {
    return Map.of("jsonrpc", "2.0", "id", id, "error", Map.of("code", code, "message", message));
  }
}
