package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class SandboxDiscoveryTest {
  private String output(String... args) {
    var saved = System.out;
    var bytes = new ByteArrayOutputStream();
    try (var out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      System.setOut(out);
      assertThat(SandboxCli.execute(args)).isZero();
      return bytes.toString(StandardCharsets.UTF_8);
    } finally {
      System.setOut(saved);
    }
  }

  @Test
  void everyDiscoveredCommandHasHelpWithoutRequiredArgumentsOrProfile() throws Exception {
    var commands =
        new ObjectMapper()
            .readTree(output("capabilities", "-f", SandboxCliTest.FILE))
            .path("commands");
    assertThat(commands.size()).isGreaterThanOrEqualTo(14);
    assertThat(output("--version")).startsWith("mnemosyne ").doesNotContain("unknown");
    var help = output("--help");
    commands
        .properties()
        .forEach(
            entry -> {
              var name = entry.getKey();
              var desc = entry.getValue().path("description").asText();
              assertThat(desc).isNotBlank();
              assertThat(help).contains(name);
              var usage = output(name, "--help");
              assertThat(usage).contains("sandbox " + name, desc);
              if (name.equals("exec") || name.equals("run")) {
                assertThat(usage).contains("-- COMMAND [ARG...]", "@file");
                assertThat(entry.getValue().path("requiredTail").asText())
                    .isEqualTo("-- COMMAND [ARG...]");
              }
            });
  }

  @Test
  void exposesArgumentContractsWithoutProfilePaths() throws Exception {
    var json = output("-f", SandboxCliTest.FILE, "capabilities");
    assertThat(json).doesNotContain("/keys/", SandboxCliTest.FILE, "hv.example.com");
    var commands = new ObjectMapper().readTree(json).path("commands");
    assertThat(commands.at("/exec/output").asText()).isEqualTo("stream");
    assertThat(commands.at("/exec/outputByOption/--session").asText()).isEqualTo("json");
    assertThat(commands.at("/exec/parameters/0/required").asBoolean(true)).isFalse();
    assertThat(commands.at("/exec/options").toString()).contains("--session");
    assertThat(commands.at("/create/output").asText()).isEqualTo("json");
    assertThat(commands.at("/copy/parameters/1/label").asText()).isEqualTo("ID:/absolute/path");
    assertThat(commands.at("/destroy/parameters/0/required").isBoolean()).isTrue();
    assertThat(commands.at("/destroy/parameters/0/required").asBoolean()).isFalse();
    assertThat(commands.at("/destroy/options").toString()).contains("--session", "--dry-run");
    var options = commands.at("/create/options");
    assertThat(options.toString()).contains("--profile", "--dry-run", "--timeout", "--name");
    assertThat(options)
        .anySatisfy(
            o -> {
              assertThat(o.at("/names/0").asText()).isEqualTo("--os");
              assertThat(o.path("required").asBoolean()).isTrue();
              assertThat(o.path("value").asText()).isEqualTo("ALIAS");
            });
  }
}
