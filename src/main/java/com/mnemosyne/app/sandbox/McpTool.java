package com.mnemosyne.app.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** The MCP allowlist and its accepted argument shapes. */
enum McpTool {
  LIST("List sandbox guests in this profile.", List.of()),
  INSPECT("Inspect a sandbox lease.", List.of("id")),
  CREATE(
      "Create a guest and wait for readiness. Set dryRun to preview. RAM in MiB, disk in GiB, ttl such as 30m.",
      List.of("os"),
      "cpu",
      "ram",
      "disk",
      "ttl",
      "name",
      "dryRun"),
  WAIT("Wait for a guest's SSH and cloud-init readiness.", List.of("id")),
  EXEC(
      "Execute guest argv with stdin closed. Returns exit code and 64 KiB per stream.",
      List.of("id", "argv")),
  READ_FILE(
      "Read up to 64 KiB of text from an absolute path inside the guest.", List.of("id", "path")),
  EXTEND("Extend a running lease by ttl, such as 15m.", List.of("id", "ttl")),
  DESTROY(
      "Preview removing one guest and its disks. Pass confirm=true to delete.",
      List.of("id"),
      "confirm");

  private final String name = "sandbox_" + name().toLowerCase(Locale.ROOT);
  private final String description;
  private final List<String> required;
  private final Set<String> fields;

  McpTool(String description, List<String> required, String... optional) {
    this.description = description;
    this.required = required;
    this.fields = new LinkedHashSet<>(required);
    fields.addAll(List.of(optional));
  }

  static McpTool named(String name) {
    for (var tool : values()) if (tool.name.equals(name)) return tool;
    return null;
  }

  Object schema(SandboxProfile profile) {
    var limits = profile.limits();
    var properties = new LinkedHashMap<String, Object>();
    for (var key : fields) {
      Object schema =
          switch (key) {
            case "os" -> Map.of("type", "string", "enum", new TreeSet<>(profile.images().keySet()));
            case "id" -> Map.of("type", "string", "pattern", "^sb-[0-9a-f]{32}$");
            case "argv" ->
                Map.of("type", "array", "minItems", 1, "items", Map.of("type", "string"));
            case "cpu" -> resource(1, limits.maxCpu());
            case "ram" -> resource(256, limits.maxRam());
            case "disk" -> resource(1, limits.maxDisk());
            case "path" -> Map.of("type", "string", "pattern", "^/");
            case "dryRun", "confirm" -> Map.of("type", "boolean");
            default -> Map.of("type", "string", "minLength", 1);
          };
      properties.put(key, schema);
    }
    return Map.of(
        "name",
        name,
        "description",
        description,
        "inputSchema",
        Map.of(
            "type",
            "object",
            "properties",
            properties,
            "required",
            required,
            "additionalProperties",
            false));
  }

  private static Object resource(int min, int max) {
    return Map.of("type", "integer", "minimum", min, "maximum", max);
  }

  void validate(JsonNode args) {
    if (!args.isObject())
      throw new IllegalArgumentException("Use only the advertised tool arguments");
    for (String key : required)
      if (!args.has(key)) throw new IllegalArgumentException("Missing " + key);
    for (var entry : args.properties()) {
      if (!fields.contains(entry.getKey()))
        throw new IllegalArgumentException("Use only the advertised tool arguments");
      if (!valid(entry.getKey(), entry.getValue()))
        throw new IllegalArgumentException("Invalid " + entry.getKey());
    }
    if (args.has("id")) Lease.uuid(args.get("id").textValue());
    if (args.has("path") && !args.get("path").textValue().startsWith("/"))
      throw new IllegalArgumentException("Use an absolute guest path");
  }

  private static boolean valid(String key, JsonNode value) {
    return switch (key) {
      case "cpu", "ram", "disk" ->
          value.isIntegralNumber() && value.canConvertToInt() && value.intValue() > 0;
      case "dryRun", "confirm" -> value.isBoolean();
      case "argv" -> validArgv(value);
      default -> validText(value) && !value.textValue().isEmpty();
    };
  }

  private static boolean validArgv(JsonNode value) {
    if (!value.isArray() || value.isEmpty()) return false;
    for (var item : value) if (!validText(item)) return false;
    return !value.get(0).textValue().isEmpty();
  }

  private static boolean validText(JsonNode value) {
    return value.isTextual()
        && value.textValue().indexOf(0) < 0
        && StandardCharsets.UTF_8.newEncoder().canEncode(value.textValue());
  }
}
