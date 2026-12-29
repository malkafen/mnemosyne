package com.mnemosyne.app.sandbox;

import java.util.*;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Model.OptionSpec;
import picocli.CommandLine.Model.PositionalParamSpec;

final class SandboxCommandCatalog {
  static final Set<String> WITH_COMMAND = Set.of("run", "exec", "job-start");
  static final String TAIL = "-- COMMAND [ARG...]";

  private SandboxCommandCatalog() {}

  static Map<String, Object> commands(CommandSpec spec) {
    var result = new TreeMap<String, Object>();
    spec.subcommands()
        .forEach((name, sub) -> result.put(name, describe(name, sub.getCommandSpec())));
    return result;
  }

  private static Map<String, Object> describe(String name, CommandSpec command) {
    var details = new LinkedHashMap<String, Object>();
    details.put("description", String.join(" ", command.usageMessage().description()));
    details.put("output", output(name));
    if (name.equals("agent")) details.put("stdin", "prompt");
    details.put(
        "parameters",
        command.positionalParameters().stream().map(SandboxCommandCatalog::parameter).toList());
    details.put(
        "options",
        command.options().stream()
            .filter(o -> !o.usageHelp() && !o.versionHelp())
            .map(SandboxCommandCatalog::option)
            .toList());
    if (WITH_COMMAND.contains(name)) details.put("requiredTail", TAIL);
    switch (name) {
      case "task" -> details.put("outputByOption", Map.of("--dry-run", "json"));
      case "exec" -> {
        details.put("outputByOption", Map.of("--session", "json"));
        details.put("exactlyOneOf", List.of("ID", "--name", "--session"));
      }
      case "destroy" -> details.put("exactlyOneOf", List.of("ID", "--session"));
    }
    return details;
  }

  private static String output(String name) {
    return switch (name) {
      case "exec", "run", "agent", "task" -> "stream";
      case "mcp" -> "json-rpc";
      default -> "json";
    };
  }

  private static Map<String, Object> parameter(PositionalParamSpec parameter) {
    return Map.of(
        "label", parameter.paramLabel(),
        "required", parameter.required(),
        "arity", parameter.arity().toString());
  }

  private static Map<String, Object> option(OptionSpec option) {
    return Map.of(
        "names", option.names(),
        "required", option.required(),
        "value", option.arity().max() == 0 ? "" : option.paramLabel(),
        "description", String.join(" ", option.description()));
  }
}
