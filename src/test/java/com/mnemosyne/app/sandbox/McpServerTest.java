package com.mnemosyne.app.sandbox;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class McpServerTest {
  private static final String INIT =
      """
      {"jsonrpc":"2.0","id":0,"method":"initialize","params":{"protocolVersion":"2025-06-18","clientInfo":{"name":"test","version":"1"},"capabilities":{}}}
      """;
  private static final String READY =
      """
      {"jsonrpc":"2.0","method":"notifications/initialized"}
      """;
  private static final String LIST =
      """
      {"jsonrpc":"2.0","id":2,"method":"tools/list"}
      """;
  private static final ObjectMapper JSON = new ObjectMapper();
  private final SandboxCli cli = mock(SandboxCli.class);
  private final SandboxService service = mock(SandboxService.class);
  private static final Lease LEASE = SandboxCliTest.L;

  private List<JsonNode> session(String input) throws Exception {
    return session(input.getBytes(UTF_8));
  }

  private List<JsonNode> session(byte[] input) throws Exception {
    var output = new ByteArrayOutputStream();
    var profile = SandboxProfile.load(Path.of(SandboxCliTest.FILE));
    when(cli.service(profile)).thenReturn(service);
    new McpServer(new SandboxTools(cli, profile)).serve(new ByteArrayInputStream(input), output);
    var replies = new ArrayList<JsonNode>();
    for (var line : output.toString(UTF_8).lines().toList()) replies.add(JSON.readTree(line));
    return replies;
  }

  private static String call(String tool, Object arguments) {
    return SandboxCli.json(
            Map.of(
                "jsonrpc",
                "2.0",
                "id",
                "abc",
                "method",
                "tools/call",
                "params",
                Map.of("name", "sandbox_" + tool, "arguments", arguments)))
        + "\n";
  }

  private JsonNode invoke(String name, Object args) throws Exception {
    return session(INIT + READY + call(name, args)).get(1);
  }

  @Test
  void handshakeAndCatalogDoNotNeedAConnection() throws Exception {
    var responses = session(LIST + INIT + LIST + READY + LIST + INIT);
    assertThat(responses).hasSize(5);
    assertThat(responses.get(0).at("/error/code").intValue()).isEqualTo(-32002);
    assertThat(responses.get(1).at("/result/protocolVersion").asText()).isEqualTo("2025-06-18");
    assertThat(responses.get(2).at("/error/code").intValue()).isEqualTo(-32002);
    var catalog = responses.get(3).at("/result/tools");
    assertThat(catalog).hasSize(8);
    assertThat(catalog.toString())
        .contains("sandbox_read_file", "debian-13", "sandbox_destroy")
        .doesNotContain("/keys/", "hv.example.com");
    for (var tool : catalog) {
      assertThat(tool.at("/inputSchema/type").asText()).isEqualTo("object");
      assertThat(tool.at("/inputSchema/additionalProperties").asBoolean(true)).isFalse();
    }
    assertThat(responses.get(4).has("error")).isTrue();
    verifyNoInteractions(service);
  }

  @Test
  void malformedAndOversizedFramesDoNotAffectTheFollowingPing() throws Exception {
    var responses =
        session(
            "{\n"
                + "x".repeat(300000)
                + "\n"
                + INIT.replace("2025-06-18", "unknown")
                + READY
                + "{\"jsonrpc\":\"2.0\",\"method\":\"ping\",\"id\":1}\n");
    assertThat(responses).hasSize(4);
    assertThat(responses.get(0).at("/error/code").intValue()).isEqualTo(-32700);
    assertThat(responses.get(1).at("/error/code").intValue()).isEqualTo(-32600);
    assertThat(responses.get(2).at("/result/protocolVersion").asText()).isEqualTo("2025-11-25");
    assertThat(responses.get(3).path("result").isObject()).isTrue();
  }

  @Test
  void notificationsNeverPerformToolActions() throws Exception {
    var message = JSON.readTree(call("destroy", Map.of("id", LEASE.id(), "confirm", true)));
    ((com.fasterxml.jackson.databind.node.ObjectNode) message).remove("id");
    assertThat(session(INIT + READY + message + "\n")).hasSize(1);
    verifyNoInteractions(service);
  }

  @Test
  void unknownToolsAndUnadvertisedInputsCannotReachTheHost() throws Exception {
    assertThat(invoke("copy", Map.of()).at("/error/code").intValue()).isEqualTo(-32602);
    for (var args :
        List.of(
            Map.of("profile", "other"),
            Map.of("os", "debian-13", "cpu", 1.5),
            Map.of("os", "debian-13", "ram", 1),
            Map.of("os", "debian-13", "dryRun", 1),
            Map.of("os", "unknown"))) {
      assertThat(invoke("create", args).at("/result/isError").asBoolean()).isTrue();
    }
    assertThat(
            invoke("exec", Map.of("id", LEASE.id(), "argv", List.of(1)))
                .at("/result/isError")
                .asBoolean())
        .isTrue();
    assertThat(
            invoke("read_file", Map.of("id", LEASE.id(), "path", "relative"))
                .at("/result/isError")
                .asBoolean())
        .isTrue();
    verifyNoInteractions(service);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void destructionRequiresExplicitConfirmation(boolean confirm) throws Exception {
    when(service.lock(any()))
        .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
    when(service.find(LEASE.id())).thenReturn(new SandboxStore.Entry(LEASE, true));
    var reply =
        invoke(
            "destroy",
            confirm ? Map.of("id", LEASE.id(), "confirm", true) : Map.of("id", LEASE.id()));
    assertThat(reply.path("id").asText()).isEqualTo("abc");
    assertThat(reply.at("/result/content/0/text").asText())
        .contains(confirm ? "destroyed" : "would_destroy");
    verify(service, times(confirm ? 1 : 0)).remove(LEASE);
    verify(service, times(confirm ? 0 : 1)).previewRemoval(LEASE);
    verify(service).close();
  }

  @Test
  void createUsesProfilePolicyAndReportsTheIdOnFailedReadiness() throws Exception {
    when(service.lock(any()))
        .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
    when(service.provision(any(), eq(false))).thenReturn(List.of(LEASE));
    doThrow(new IOException("/keys/guest")).when(service).ready(LEASE);
    var reply = invoke("create", Map.of("os", "debian-13", "ttl", "1h"));
    assertThat(reply.at("/result/isError").asBoolean()).isTrue();
    assertThat(reply.at("/result/content/0/text").asText())
        .contains(LEASE.id())
        .doesNotContain("/keys/");
    verify(service, never()).remove(any());
  }

  @Test
  void commandResultsAreBoundedAndFramedEvenOnFailure() throws Exception {
    var tools = mock(SandboxTools.class);
    var result =
        SessionExec.capture(
            LEASE,
            List.of("sh", "-c", "cat; head -c 100000 /dev/zero | tr '\\0' a; echo err >&2; exit 4"),
            Duration.ofSeconds(5),
            65536);
    when(tools.run(eq(McpTool.EXEC), any())).thenReturn(result);
    String input = INIT + READY + call("exec", Map.of("id", LEASE.id(), "argv", List.of("true")));
    var bytes = new ByteArrayOutputStream();
    new McpServer(tools).serve(new ByteArrayInputStream(input.getBytes(UTF_8)), bytes);
    var lines = bytes.toString(UTF_8).lines().toList();
    assertThat(lines).hasSize(2);
    var reply = JSON.readTree(lines.get(1));
    assertThat(reply.at("/result/isError").asBoolean()).isTrue();
    var command = JSON.readTree(reply.at("/result/content/0/text").asText());
    assertThat(command.path("stdout").asText()).hasSize(65536);
    assertThat(command.path("stdoutTruncated").asBoolean()).isTrue();
    assertThat(command.path("stderr").asText()).isEqualTo("err\n");
    assertThat(command.path("exitCode").intValue()).isEqualTo(4);
  }

  @Test
  void rejectsConflictingRpcEnvelopesWithoutCallingTools() throws Exception {
    var destroy = call("destroy", Map.of("id", LEASE.id(), "confirm", true));
    var responses =
        session(
            INIT
                + READY
                + destroy.replaceFirst("\\{", "{\"result\":{},")
                + destroy.replaceFirst("\\{", "{\"error\":{},")
                + LIST);
    assertThat(responses).hasSize(4);
    assertThat(responses.get(1).at("/error/code").intValue()).isEqualTo(-32600);
    assertThat(responses.get(2).at("/error/code").intValue()).isEqualTo(-32600);
    assertThat(responses.get(3).at("/result/tools")).hasSize(8);
    verifyNoInteractions(service);
  }

  @Test
  void handlesExactByteLimitsInvalidUtf8AndDuplicateKeys() throws Exception {
    var ping = "{\"jsonrpc\":\"2.0\",\"method\":\"ping\",\"id\":\"🚀\"}";
    var exact = ping + " ".repeat(256 * 1024 - ping.getBytes(UTF_8).length);
    var frames = new ByteArrayOutputStream();
    frames.write((exact + "\n" + exact + " \n").getBytes(UTF_8));
    frames.write(new byte[] {(byte) 0xc3, '\n'});
    frames.write(
        (ping.replace("\"id\":", "\"id\":1,\"id\":") + "\n" + ping + "\r\n").getBytes(UTF_8));
    var responses = session(frames.toByteArray());
    assertThat(responses).hasSize(5);
    assertThat(responses.get(0).get("id").asText()).isEqualTo("🚀");
    assertThat(responses.get(1).at("/error/code").intValue()).isEqualTo(-32600);
    assertThat(responses.get(2).at("/error/code").intValue()).isEqualTo(-32700);
    assertThat(responses.get(3).at("/error/code").intValue()).isEqualTo(-32700);
    assertThat(responses.get(4)).isEqualTo(responses.get(0));
    verifyNoInteractions(service);
  }

  @Test
  void stopsBeforeFurtherToolCallsWhenClientOutputCloses() throws Exception {
    var closed = new PrintStream(OutputStream.nullOutputStream());
    closed.close();
    String input = INIT + READY + call("destroy", Map.of("id", LEASE.id(), "confirm", true));
    var tools = mock(SandboxTools.class);
    assertThatThrownBy(
            () ->
                new McpServer(tools).serve(new ByteArrayInputStream(input.getBytes(UTF_8)), closed))
        .isInstanceOf(IOException.class);
    verifyNoInteractions(tools);
  }

  @Test
  void malformedInitializationCanBeRetriedAndUnknownMethodsDoNotBreakTheSession() throws Exception {
    var replies =
        session(
            READY
                + INIT.replace("clientInfo", "other")
                + INIT
                + LIST
                + READY
                + LIST.replace("tools/list", "unknown")
                + LIST.replace("\"id\":2", "\"id\":2,\"params\":[]")
                + LIST);
    assertThat(replies).hasSize(6);
    assertThat(replies.get(0).at("/error/code").intValue()).isEqualTo(-32602);
    assertThat(replies.get(1).at("/result/serverInfo/name").asText()).isEqualTo("mnemosyne");
    assertThat(replies.get(2).at("/error/code").intValue()).isEqualTo(-32002);
    assertThat(replies.get(3).at("/error/code").intValue()).isEqualTo(-32601);
    assertThat(replies.get(4).at("/error/code").intValue()).isEqualTo(-32602);
    assertThat(replies.get(5).at("/result/tools")).hasSize(8);
    verifyNoInteractions(service);
  }

  @Test
  void toolsAdvertiseTheActiveResourcePolicy() throws Exception {
    var catalog = session(INIT + READY + LIST).get(1).at("/result/tools");
    var create =
        catalog
            .valueStream()
            .filter(t -> t.path("name").asText().equals("sandbox_create"))
            .findFirst()
            .orElseThrow()
            .at("/inputSchema/properties");
    assertThat(create.at("/cpu/maximum").intValue()).isEqualTo(4);
    assertThat(create.at("/ram/minimum").intValue()).isEqualTo(256);
    assertThat(create.at("/ram/maximum").intValue()).isEqualTo(4096);
    assertThat(create.at("/disk/maximum").intValue()).isEqualTo(40);
    verifyNoInteractions(service);
  }

  @Test
  void unexpectedServiceErrorsStayPrivateAndDoNotAbortTheSession() throws Exception {
    when(service.list()).thenThrow(new IOException("/keys/guest"));
    var replies = session(INIT + READY + call("list", Map.of()) + LIST);
    assertThat(replies.get(1).at("/result/isError").asBoolean()).isTrue();
    assertThat(replies.get(1).toString()).doesNotContain("/keys/");
    assertThat(replies.get(2).at("/result/tools")).hasSize(8);
    verify(service).close();
  }

  @Test
  void interruptDuringReadinessStopsFurtherRequestsAndClosesService() throws Exception {
    when(service.usable(LEASE.id())).thenReturn(LEASE);
    doThrow(new InterruptedException("cancel")).when(service).ready(LEASE);
    var input = INIT + READY + call("wait", Map.of("id", LEASE.id())) + call("list", Map.of());
    assertThatThrownBy(() -> session(input)).isInstanceOf(InterruptedException.class);
    verify(service).close();
    verify(service, never()).list();
  }

  @Test
  void missingAndNonObjectArgumentsDoNotReachServices() throws Exception {
    for (Object args : List.of(List.of(), false, Map.of(), Map.of("id", LEASE.id(), "other", 1))) {
      assertThat(invoke("inspect", args).at("/result/isError").asBoolean()).isTrue();
    }
    verifyNoInteractions(service);
  }

  @Test
  void commandLineRestoresStdoutAndKeepsFramesSeparate() throws Exception {
    var input = System.in;
    var output = System.out;
    var bytes = new ByteArrayOutputStream();
    try (var protocol = new PrintStream(bytes, true, UTF_8)) {
      System.setIn(new ByteArrayInputStream((INIT + READY + LIST).getBytes(UTF_8)));
      System.setOut(protocol);
      assertThat(SandboxCli.execute("mcp", "--profile", SandboxCliTest.FILE)).isZero();
      assertThat(System.out).isSameAs(protocol);
    } finally {
      System.setIn(input);
      System.setOut(output);
    }
    var replies = bytes.toString(UTF_8).lines().toList();
    assertThat(replies).hasSize(2);
    assertThat(JSON.readTree(replies.get(1)).at("/result/tools").size()).isEqualTo(8);
  }
}
