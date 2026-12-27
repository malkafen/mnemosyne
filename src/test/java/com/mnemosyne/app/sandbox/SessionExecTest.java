package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.mockito.MockedConstruction;

@Timeout(15)
class SessionExecTest {
  private static final Lease FIRST = SandboxCliTest.L;
  private static final Lease SECOND = guest("c", "job");
  private static final Lease OTHER = guest("d", "another");
  private static final List<String> COMMAND = List.of("echo", "--help", "@file", "x y", "");

  private static Lease guest(String digit, String session) {
    return new Lease(
        "sb-" + digit.repeat(32),
        FIRST.owner(),
        session,
        FIRST.pool(),
        FIRST.network(),
        FIRST.os(),
        FIRST.cidr(),
        1,
        1024,
        10,
        10,
        4102444800L,
        "client");
  }

  private JsonNode run(int status, MockedConstruction.MockInitializer<SandboxService> prepare)
      throws Exception {
    var saved = System.out;
    var bytes = new ByteArrayOutputStream();
    try (var services = mockConstruction(SandboxService.class, prepare);
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      System.setOut(out);
      assertEquals(
          status,
          SandboxCli.execute(
              "-f",
              SandboxCliTest.FILE,
              "exec",
              "--session",
              "job",
              "--",
              "echo",
              "--help",
              "@file",
              "x y",
              ""));
      var service = services.constructed().get(0);
      verify(service).list();
      verify(service, never()).sessionGuest(OTHER);
    } finally {
      System.setOut(saved);
    }
    return new ObjectMapper().readTree(bytes.toByteArray());
  }

  private void list(SandboxService service, Lease... leases) throws Exception {
    when(service.list())
        .thenReturn(
            java.util.Arrays.stream(leases).map(l -> new SandboxStore.Entry(l, true)).toList());
    when(service.remaining(any())).thenReturn(Duration.ofSeconds(5));
  }

  private void script(SandboxService service, Lease lease, String script) throws Exception {
    var guest = mock(Guest.class);
    when(service.sessionGuest(lease)).thenReturn(guest);
    when(guest.pinnedCommand(COMMAND)).thenReturn(List.of("sh", "-c", script));
  }

  @Test
  void runsInParallelWithClosedStdinAndSeparateOutputSortedById() throws Exception {
    var barrier = new CyclicBarrier(2);
    var results =
        run(
            1,
            (s, ctx) -> {
              list(s, SECOND, OTHER, FIRST);
              for (var lease : List.of(FIRST, SECOND)) {
                var guest = mock(Guest.class);
                when(s.sessionGuest(lease)).thenReturn(guest);
                when(guest.pinnedCommand(COMMAND))
                    .thenAnswer(
                        i -> {
                          barrier.await(5, TimeUnit.SECONDS);
                          String script =
                              lease.equals(FIRST)
                                  ? "cat; echo first; echo err >&2; exit 23"
                                  : "echo second";
                          return List.of("sh", "-c", script);
                        });
              }
            });
    assertEquals(2, results.size());
    assertEquals(FIRST.id(), results.at("/0/id").asText());
    assertEquals(23, results.at("/0/exitCode").asInt());
    assertEquals("first\n", results.at("/0/stdout").asText());
    assertEquals("err\n", results.at("/0/stderr").asText());
    assertEquals(SECOND.id(), results.at("/1/id").asText());
    assertEquals("client", results.at("/1/name").asText());
    assertEquals("second\n", results.at("/1/stdout").asText());
    assertEquals("", results.at("/1/stderr").asText());
    assertEquals(0, results.at("/1/exitCode").intValue());
  }

  @Test
  void drainsBothPipesAfterTheLimitAndKeepsArrayForOneGuest() throws Exception {
    var results =
        run(
            0,
            (s, ctx) -> {
              list(s, FIRST);
              script(s, FIRST, "head -c 200000 /dev/zero >&2; head -c 200000 /dev/zero");
            });
    assertTrue(results.isArray());
    assertEquals(1, results.size());
    for (var stream : List.of("stdout", "stderr")) {
      assertEquals(65536, results.get(0).path(stream).asText().length());
      assertTrue(results.get(0).path(stream + "Truncated").asBoolean());
    }
  }

  @Test
  void failedGuestDoesNotPreventOtherCommands() throws Exception {
    var results =
        run(
            1,
            (s, ctx) -> {
              list(s, FIRST, SECOND);
              when(s.sessionGuest(FIRST)).thenThrow(new IllegalStateException("expired"));
              script(s, SECOND, "echo ok");
            });
    assertTrue(results.at("/0/exitCode").isNull());
    assertEquals("expired", results.at("/0/message").asText());
    assertEquals("ok\n", results.at("/1/stdout").asText());
  }

  @Test
  void respectsRemainingLifetime() throws Exception {
    var results =
        run(
            1,
            (s, ctx) -> {
              list(s, FIRST);
              when(s.remaining(FIRST)).thenReturn(Duration.ofMillis(100));
              script(s, FIRST, "exec sleep 20");
            });
    assertTrue(results.at("/0/exitCode").isNull());
    assertEquals("Guest command timed out", results.at("/0/message").asText());
  }

  @Test
  void rejectsEmptySession() throws Exception {
    try (var services = mockConstruction(SandboxService.class, (s, ctx) -> list(s, OTHER))) {
      assertEquals(
          2,
          SandboxCli.execute("-f", SandboxCliTest.FILE, "exec", "--session", "job", "--", "true"));
      verify(services.constructed().get(0), never()).sessionGuest(any());
    }
  }

  @Test
  void invalidSelectionNeverConnects() {
    try (var services = mockConstruction(SandboxService.class)) {
      for (String args :
          List.of(
              "exec",
              "exec --session=",
              "exec --session bad/id",
              "exec bad",
              "exec " + FIRST.id() + " --session job")) {
        assertEquals(
            2,
            SandboxCli.execute(("-f " + SandboxCliTest.FILE + " " + args + " -- true").split(" ")));
      }
      assertEquals(2, SandboxCli.execute("-f", SandboxCliTest.FILE, "exec", "--session", "job"));
      assertTrue(services.constructed().isEmpty());
    }
  }

  @Test
  void explicitIdKeepsStreamingAndTheGuestExitCode() throws Exception {
    var live = guest("a", "job");
    try (var hypervisor = mockStatic(Hypervisor.class);
        var stores =
            mockConstruction(
                SandboxStore.class,
                (store, context) -> when(store.runningGuest(live.id())).thenReturn(live));
        var guests =
            mockConstruction(
                Guest.class,
                (guest, context) -> when(guest.exec(eq(List.of("false")), any())).thenReturn(23))) {
      var conn = mock(Connect.class);
      hypervisor
          .when(
              () -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
          .thenReturn(conn);
      assertEquals(
          23, SandboxCli.execute("-f", SandboxCliTest.FILE, "exec", live.id(), "--", "false"));
      verify(stores.constructed().get(0), never()).all();
      verify(guests.constructed().get(0)).exec(eq(List.of("false")), any());
    }
  }

  @Test
  void validatesTheCurrentLeaseBeforeSsh(@TempDir Path dir) throws Exception {
    var profile = SandboxProfile.load(Path.of(SandboxCliTest.FILE));
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      var conn = mock(Connect.class);
      hypervisor
          .when(
              () -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
          .thenReturn(conn);
      var domain = mock(Domain.class);
      when(conn.domainLookupByUUIDString(FIRST.uuid())).thenReturn(domain);
      when(domain.isActive()).thenReturn(1);
      when(domain.isPersistent()).thenReturn(1);
      var lease =
          new Lease(
              FIRST.id(),
              profile.owner(),
              "job",
              profile.pool(),
              profile.network(),
              FIRST.os(),
              FIRST.cidr(),
              1,
              1024,
              10,
              10,
              4102444800L,
              null);
      var xml =
          "<domain><name>%s</name><uuid>%s</uuid>%s<devices><interface><source network='%s'/></interface></devices></domain>"
              .formatted(lease.id(), lease.uuid(), lease.metadata(), lease.network());
      when(domain.getXMLDesc(anyInt())).thenReturn(xml);
      try (var service = new SandboxService(profile, dir, Duration.ofMinutes(1))) {
        assertEquals(lease.id(), service.sessionGuest(lease).id());
        when(domain.getXMLDesc(anyInt()))
            .thenReturn(xml.replace("session=\"job\"", "session=\"other\""));
        assertThrows(IllegalStateException.class, () -> service.sessionGuest(lease));
      }
    }
  }
}
