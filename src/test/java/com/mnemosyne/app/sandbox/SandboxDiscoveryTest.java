package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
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
              if (name.equals("exec") || name.equals("run") || name.equals("job-start")) {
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
    var capabilities = new ObjectMapper().readTree(json);
    assertThat(capabilities.path("cpuMode").asText()).isEqualTo("host-model");
    var commands = capabilities.path("commands");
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
    assertThat(options.toString())
        .contains("--profile", "--timeout", "--name")
        .doesNotContain("\"--help\"", "\"--version\"");
    assertThat(options)
        .anySatisfy(
            o -> {
              assertThat(o.at("/names/0").asText()).isEqualTo("--dry-run");
              assertThat(o.path("value").textValue()).isEmpty();
            });
    assertThat(options)
        .anySatisfy(
            o -> {
              assertThat(o.at("/names/0").asText()).isEqualTo("--os");
              assertThat(o.path("required").asBoolean()).isTrue();
              assertThat(o.path("value").asText()).isEqualTo("ALIAS");
            });
  }

  @Test
  void describesStreamingCommandsAndTheirInputAndOutputModes() throws Exception {
    var commands =
        new ObjectMapper()
            .readTree(output("capabilities", "-f", SandboxCliTest.FILE))
            .path("commands");
    for (String name : List.of("run", "agent", "task"))
      assertThat(commands.path(name).path("output").asText()).as(name).isEqualTo("stream");
    assertThat(commands.at("/agent/stdin").asText()).isEqualTo("prompt");
    assertThat(commands.at("/task/outputByOption/--dry-run").asText()).isEqualTo("json");
    assertThat(commands.at("/mcp/output").asText()).isEqualTo("json-rpc");
    assertThat(commands.at("/job-start/output").asText()).isEqualTo("json");
  }

  @Test
  void describesSelectorChoicesAndIdMultiplicity() throws Exception {
    var mapper = new ObjectMapper();
    var commands =
        mapper.readTree(output("capabilities", "-f", SandboxCliTest.FILE)).path("commands");
    assertThat(commands.at("/inspect/parameters/0/arity").asText()).isEqualTo("1");
    assertThat(commands.at("/exec/parameters/0/arity").asText()).isEqualTo("0..1");
    assertThat(commands.at("/destroy/parameters/0/arity").asText()).isEqualTo("0..*");
    assertThat(commands.at("/exec/exactlyOneOf"))
        .isEqualTo(mapper.valueToTree(List.of("ID", "--name", "--session")));
    assertThat(commands.at("/destroy/exactlyOneOf"))
        .isEqualTo(mapper.valueToTree(List.of("ID", "--session")));
    assertThat(commands.path("inspect").has("exactlyOneOf")).isFalse();
  }

  @Test
  void onlyValidSelectorChoicesReachTheConnectionStep() throws Exception {
    String id = SandboxCliTest.L.id();
    String other = "sb-" + "a".repeat(32);
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      hypervisor
          .when(
              () -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
          .thenThrow(new IOException("offline"));
      for (String invalid :
          new String[] {
            "exec -- true",
            "exec " + id + " " + other + " -- true",
            "exec --name db --session job -- true",
            "destroy",
            "destroy " + id + " --session job"
          }) assertThat(parse(invalid)).as(invalid).isEqualTo(2);
      hypervisor.verifyNoInteractions();
      for (String valid :
          new String[] {
            "exec " + id + " -- true",
            "exec --name db -- true",
            "exec --session job -- true",
            "destroy " + id,
            "destroy " + id + " " + other,
            "destroy --session job"
          }) assertThat(parse(valid)).as(valid).isEqualTo(1);
      hypervisor.verify(
          () -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)),
          times(6));
    }
  }

  private int parse(String args) {
    return SandboxCli.execute(("-f " + SandboxCliTest.FILE + " " + args).split(" "));
  }
}
