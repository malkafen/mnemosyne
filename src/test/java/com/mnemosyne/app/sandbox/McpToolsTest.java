package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.nio.file.*;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Connect;

@Timeout(20)
class McpToolsTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final String ID = SandboxCliTest.L.id();
  private static final Duration TIMEOUT = Duration.ofSeconds(5);
  private final SandboxCli cli = mock(SandboxCli.class);
  private SandboxProfile profile;
  private SandboxTools tools;
  private Lease lease;
  @TempDir Path state;

  @BeforeEach
  void setUp() throws Exception {
    profile = SandboxProfile.load(Path.of(SandboxCliTest.FILE));
    tools = new SandboxTools(cli, profile);
    var now = Instant.now().getEpochSecond();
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
            now,
            now + 600,
            "review");
  }

  private JsonNode run(McpTool tool, Object args) throws Exception {
    var tree = JSON.valueToTree(args);
    tool.validate(tree);
    return JSON.valueToTree(tools.run(tool, tree));
  }

  private void connect(SandboxStore store) throws Exception {
    try (var hv = mockStatic(Hypervisor.class);
        var stores =
            mockConstruction(
                SandboxStore.class,
                withSettings().defaultAnswer(org.mockito.AdditionalAnswers.delegatesTo(store)))) {
      var connection = mock(Connect.class);
      hv.when(() -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
          .thenReturn(connection);
      var service = new SandboxService(profile, state, TIMEOUT);
      when(cli.service(profile)).thenReturn(service);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void createsExactlyOneGuestAndWaitsOnlyForActualCreation(boolean preview) throws Exception {
    var service = mock(SandboxService.class);
    when(cli.service(profile)).thenReturn(service);
    when(service.lock(any()))
        .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
    var request =
        new SandboxService.Request(
            "debian-13", new SandboxProfile.Specs(4, 4096, 40, Duration.ofHours(2)), 1, "review");
    when(service.provision(request, preview)).thenReturn(List.of(lease));
    var reply =
        run(
            McpTool.CREATE,
            Map.of(
                "os",
                "debian-13",
                "name",
                "review",
                "cpu",
                4,
                "ram",
                4096,
                "disk",
                40,
                "ttl",
                "2h",
                "dryRun",
                preview));
    assertThat(reply.path("status").asText()).isEqualTo(preview ? "planned" : "ready");
    verify(service).provision(request, preview);
    verify(service, times(preview ? 0 : 1)).ready(lease);
    verify(service).close();
  }

  @Test
  void listInspectAndWaitUseTheCurrentProfileAndVerifiedLease() throws Exception {
    var service = mock(SandboxService.class);
    when(cli.service(profile)).thenReturn(service);
    when(service.list()).thenReturn(List.of(new SandboxStore.Entry(lease, true)));
    when(service.find(ID)).thenReturn(new SandboxStore.Entry(lease, false));
    when(service.usable(ID)).thenReturn(lease);
    assertThat(run(McpTool.LIST, Map.of()).at("/0/status").asText()).isEqualTo("running");
    assertThat(run(McpTool.INSPECT, Map.of("id", ID)).path("status").asText()).isEqualTo("stopped");
    assertThat(run(McpTool.WAIT, Map.of("id", ID)).path("status").asText()).isEqualTo("ready");
    var order = inOrder(service);
    order.verify(service).usable(ID);
    order.verify(service).ready(lease);
    verify(service, times(3)).close();
  }

  @Test
  void extensionUsesConfiguredMaxLifetime() throws Exception {
    var store = mock(SandboxStore.class);
    connect(store);
    var extra = Duration.ofMinutes(15);
    var updated = lease.extend(extra, profile.limits().maxTtl());
    when(store.extend(ID, extra, profile.limits().maxTtl())).thenReturn(updated);
    var reply = run(McpTool.EXTEND, Map.of("id", ID, "ttl", "15m"));
    assertThat(reply.get("expiresAt").asText())
        .isEqualTo(Instant.ofEpochSecond(updated.expires()).toString());
    verify(store).extend(ID, extra, Duration.ofHours(2));
  }

  @Test
  void execPreservesArgumentsAndReportsIndependentTruncation() throws Exception {
    var store = mock(SandboxStore.class);
    connect(store);
    when(store.runningGuest(ID)).thenReturn(lease);
    var argv = List.of("printf", "%s", "'\n@file", "", "$HOME", "--help");
    try (var guests =
        mockConstruction(
            Guest.class,
            (guest, context) ->
                when(guest.pinnedCommand(argv))
                    .thenReturn(
                        List.of("sh", "-c", "cat; printf ok; head -c 65537 /dev/zero >&2")))) {
      var reply = run(McpTool.EXEC, Map.of("id", ID, "argv", argv));
      assertThat(reply.path("exitCode").intValue()).isZero();
      assertThat(reply.path("stdout").asText()).isEqualTo("ok");
      assertThat(reply.path("stdoutTruncated").asBoolean()).isFalse();
      assertThat(reply.path("stderr").asText()).hasSize(65536);
      assertThat(reply.path("stderrTruncated").asBoolean()).isTrue();
      verify(guests.constructed().get(0)).pinnedCommand(argv);
      verify(store).runningGuest(ID);
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 65535, 65536, 65537, 100000})
  void readsOnlyOneExtraByteToDetectTruncation(int size) throws Exception {
    var store = mock(SandboxStore.class);
    connect(store);
    when(store.runningGuest(ID)).thenReturn(lease);
    var file = Files.writeString(state.resolve("'quoted' @arg"), "x".repeat(size));
    try (var guests =
        mockConstruction(
            Guest.class,
            (guest, context) ->
                when(guest.pinnedCommand(anyList())).thenAnswer(i -> i.getArgument(0)))) {
      var reply = run(McpTool.READ_FILE, Map.of("id", ID, "path", file.toString()));
      assertThat(reply.path("stdout").asText()).hasSize(Math.min(size, 65536));
      assertThat(reply.path("stdoutTruncated").asBoolean()).isEqualTo(size > 65536);
      verify(guests.constructed().get(0))
          .pinnedCommand(List.of("head", "-c", "65537", "--", file.toString()));
    }
  }

  @Test
  void expiredGuestNeverStartsATransport() throws Exception {
    var store = mock(SandboxStore.class);
    connect(store);
    when(store.runningGuest(ID)).thenThrow(new IllegalStateException("Sandbox lease expired"));
    try (var guests = mockConstruction(Guest.class)) {
      assertThatThrownBy(() -> run(McpTool.EXEC, Map.of("id", ID, "argv", List.of("true"))))
          .hasMessageContaining("expired");
      assertThat(guests.constructed()).isEmpty();
    }
  }

  @Test
  void validatesPolicyAndLiteralArgumentsBeforeConnection() {
    for (Object args :
        List.of(
            Map.of("os", "debian-13", "cpu", 5),
            Map.of("os", "debian-13", "cpu", Long.MAX_VALUE),
            Map.of("os", "debian-13", "disk", 41),
            Map.of("os", "debian-13", "ttl", "121m"),
            Map.of("os", "debian-13", "name", "bad name"))) {
      assertThatThrownBy(() -> run(McpTool.CREATE, args))
          .isInstanceOf(IllegalArgumentException.class);
    }
    for (Object argv :
        List.of(List.of(), List.of(""), List.of("echo", "a\0b"), List.of("echo", "\ud800"), "cat"))
      assertThatThrownBy(() -> run(McpTool.EXEC, Map.of("id", ID, "argv", argv)))
          .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> run(McpTool.EXTEND, Map.of("id", ID, "ttl", "0s")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> run(McpTool.DESTROY, Map.of("id", ID, "confirm", "true")))
        .isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(cli);
  }

  @Test
  void commandTimeoutStopsTheProcessAndClosesTheService() throws Exception {
    var store = mock(SandboxStore.class);
    connect(store);
    var connected = spy(cli.service(profile));
    when(cli.service(profile)).thenReturn(connected);
    when(store.runningGuest(ID)).thenReturn(lease);
    doReturn(Duration.ofMillis(100)).when(connected).remaining(lease);
    try (var guests =
        mockConstruction(
            Guest.class,
            (guest, context) ->
                when(guest.pinnedCommand(anyList())).thenReturn(List.of("sleep", "10")))) {
      assertThatThrownBy(() -> run(McpTool.EXEC, Map.of("id", ID, "argv", List.of("test"))))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessage("Guest command timed out")
          .hasCauseInstanceOf(java.util.concurrent.TimeoutException.class);
      verify(connected).close();
    }
  }
}
