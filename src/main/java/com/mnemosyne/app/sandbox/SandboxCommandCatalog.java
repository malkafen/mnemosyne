package com.mnemosyne.app.sandbox;

import java.util.*;
import picocli.CommandLine.Model.CommandSpec;

final class SandboxCommandCatalog {
  private static final Set<String> STREAM = Set.of("exec", "run");
  static final Set<String> WITH_COMMAND = Set.of("run", "exec", "job-start");
  static final String TAIL = "-- COMMAND [ARG...]";

  private SandboxCommandCatalog() {}

  static Map<String, Object> commands(CommandSpec spec) {
    var result = new TreeMap<String, Object>();
    spec.subcommands()
        .forEach(
            (name, sub) -> {
              var c = sub.getCommandSpec();
              var details = new LinkedHashMap<String, Object>();
              details.put("description", String.join(" ", c.usageMessage().description()));
              details.put(
                  "output", STREAM.contains(name) || name.equals("agent") ? "stream" : "json");
              if (name.equals("agent")) details.put("stdin", "prompt");
              details.put(
                  "parameters",
                  c.positionalParameters().stream()
                      .map(
                          a ->
                              Map.of(
                                  "label",
                                  a.paramLabel(),
                                  "required",
                                  a.required(),
                                  "arity",
                                  a.arity().toString()))
                      .toList());
              details.put(
                  "options",
                  c.options().stream()
                      .filter(o -> !o.usageHelp() && !o.versionHelp())
                      .map(
                          o ->
                              Map.of(
                                  "names",
                                  o.names(),
                                  "required",
                                  o.required(),
                                  "value",
                                  o.arity().max() == 0 ? "" : o.paramLabel(),
                                  "description",
                                  String.join(" ", o.description())))
                      .toList());
              if (WITH_COMMAND.contains(name)) details.put("requiredTail", TAIL);
              if (name.equals("mcp")) details.put("output", "json-rpc");
              if (name.equals("task")) {
                details.put("output", "stream");
                details.put("outputByOption", Map.of("--dry-run", "json"));
              }
              if (name.equals("exec")) {
                details.put("outputByOption", Map.of("--session", "json"));
                details.put("exactlyOneOf", List.of("ID", "--name", "--session"));
              }
              if (name.equals("destroy")) details.put("exactlyOneOf", List.of("ID", "--session"));
              result.put(name, details);
            });
    return result;
  }
}
