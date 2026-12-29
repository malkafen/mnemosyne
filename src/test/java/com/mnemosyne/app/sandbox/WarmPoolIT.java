package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Connect;
import org.libvirt.LibvirtException;
import org.mockito.MockedStatic;

class WarmPoolIT {
  @TempDir Path dir;
  private SandboxService service;
  private MockedStatic<Hypervisor> hypervisor;
  private WarmPool pool;
  private Lease pending;
  private List<String> probe = List.of("true");

  private Path pin(Lease lease) {
    return dir.resolve(lease.id() + ".known_hosts");
  }

  @BeforeEach
  void start() throws Exception {
    Connect connection;
    try {
      connection = new Connect("test:///default");
    } catch (UnsatisfiedLinkError | NoClassDefFoundError | LibvirtException e) {
      if ("true".equals(System.getenv("CI"))) throw new IllegalStateException(e);
      Assumptions.abort("libvirt test driver unavailable");
      return;
    }
    hypervisor = mockStatic(Hypervisor.class);
    hypervisor
        .when(() -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
        .thenReturn(connection);
    var config =
        Files.readString(Path.of(SandboxCliTest.FILE))
            .replace("lab-net", "default")
            .replace("lab-images", "default-pool");
    var p = SandboxProfile.load(Files.writeString(dir.resolve("pool.yml"), config));
    service = spy(new SandboxService(p, dir, Duration.ofSeconds(10)));
    pool = new WarmPool(p, "debian-13", p.defaults());
    var now = Instant.now();
    pending =
        new Lease(
            "sb-" + "cd".repeat(16),
            p.owner(),
            "warming-trial",
            p.pool(),
            p.network(),
            pool.os(),
            p.addresses().get(0),
            1,
            1024,
            10,
            now.getEpochSecond(),
            now.plus(p.defaults().ttl()).getEpochSecond(),
            null);
    doAnswer(
            i -> {
              SandboxExtendIT.defineGuest(connection, pending);
              return List.of(pending);
            })
        .when(service)
        .warm(any(), eq(false));
    doAnswer(
            i -> {
              Files.writeString(pin(i.getArgument(0)), "pin");
              return null;
            })
        .when(service)
        .ready(any());
    doAnswer(
            i -> {
              var guest = spy((Guest) i.callRealMethod());
              doAnswer(
                      call -> {
                        var args = (List<?>) call.callRealMethod();
                        assertTrue(args.contains("-oStrictHostKeyChecking=yes"));
                        assertTrue(args.contains("-oUserKnownHostsFile=" + pin(i.getArgument(0))));
                        assertTrue(
                            args.get(args.size() - 1)
                                .toString()
                                .contains("cloud-init status --wait"));
                        return probe;
                      })
                  .when(guest)
                  .pinnedReadinessProbe();
              return guest;
            })
        .when(service)
        .guest(any());
  }

  @AfterEach
  void close() throws Exception {
    if (hypervisor != null) hypervisor.close();
    if (service != null) service.close();
  }

  @Test
  void acquiredGuestKeepsExpiryAndCannotBeClaimedAgain() throws Exception {
    var idle = service.lock(() -> pool.fill(service, 1, false)).get(0);
    assertEquals("warm", SandboxCli.view(service.find(idle.id())).get("status"));
    assertThrows(IllegalStateException.class, () -> service.store.runningGuest(idle.id()));
    assertThrows(IllegalStateException.class, () -> service.usable(idle.id()));
    assertThrows(IllegalStateException.class, () -> service.reset(idle.id()));
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ofHours(1)));
    Files.delete(pin(idle));
    assertThrows(IOException.class, () -> pool.acquire(service, Duration.ZERO));
    Files.writeString(pin(idle), "pin");
    assertTrue(pool.fill(service, 1, false).isEmpty());
    var acquired = service.lock(() -> pool.acquire(service, Duration.ofMinutes(5)));
    assertFalse(acquired.reserved());
    assertEquals(idle.withSession(acquired.session()), acquired);
    assertEquals(acquired, service.store.runningGuest(acquired.id()));
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    verify(service, times(1)).warm(any(), eq(false));
  }

  @Test
  void unreadyGuestCannotBeClaimedOrUsed() throws Exception {
    doThrow(new IOException("not ready")).when(service).ready(any());
    assertThrows(IOException.class, () -> pool.fill(service, 1, false));
    assertEquals(pending, service.find(pending.id()).lease());
    assertThrows(IllegalStateException.class, () -> service.store.runningGuest(pending.id()));
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void fillDoesNotCountGuestsWhosePinIsMissing(boolean dry) throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    Files.delete(pin(idle));
    assertThrows(IOException.class, () -> pool.fill(service, 1, dry));
    assertEquals(idle, service.find(idle.id()).lease());
    verify(service, times(1)).warm(any(), anyBoolean());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "suffix", "address", "future", "cpu", "ram", "disk", "os", "name", "expired", "ttl"
      })
  void malformedAndIncompatibleReservationsAreIgnored(String field) throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    var changed =
        new Lease(
            idle.id(),
            idle.owner(),
            field.equals("suffix") ? idle.session() + "-extra" : idle.session(),
            idle.pool(),
            idle.network(),
            field.equals("os") ? "other" : idle.os(),
            field.equals("address") ? "192.0.2.200/24" : idle.cidr(),
            field.equals("cpu") ? 2 : idle.cpu(),
            field.equals("ram") ? 2048 : idle.ram(),
            field.equals("disk") ? 11 : idle.disk(),
            field.equals("future") ? idle.created() + 900 : idle.created() - 30,
            switch (field) {
              case "expired" -> idle.created();
              case "ttl" -> idle.expires() + 7200;
              default -> idle.expires();
            },
            field.equals("name") ? "worker" : null);
    service.libvirt().checked(idle, d -> SandboxStore.writeLease(d, idle, changed));
    var failure =
        assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    assertTrue(failure.getMessage().contains("No matching"));
    assertEquals(changed, service.find(idle.id()).lease());
    verify(service, never()).guest(changed);
  }

  @Test
  void failedProbeLeavesAnIdleLeaseReservedAndPreviewDoesNotOpenSsh() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    probe = List.of("false");
    assertTrue(pool.fill(service, 1, true).isEmpty());
    assertThrows(IOException.class, () -> pool.fill(service, 1, false));
    assertThrows(IOException.class, () -> pool.acquire(service, Duration.ZERO));
    assertEquals(idle, service.find(idle.id()).lease());
    assertThrows(IllegalStateException.class, () -> service.store.runningGuest(idle.id()));
  }

  @Test
  void aLostPinDuringInitialReadinessCannotPublishAnIdleGuest() throws Exception {
    doNothing().when(service).ready(any());
    assertThrows(IOException.class, () -> pool.fill(service, 1, false));
    assertEquals(pending, service.find(pending.id()).lease());
  }

  @Test
  void stoppedReservationRemainsUnavailable() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    service.libvirt().checked(idle, d -> d.destroy());
    assertEquals("stopped", SandboxCli.view(service.find(idle.id())).get("status"));
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
  }

  @Test
  void snapshotBlocksAClaimBeforeTheSshProbe() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    service
        .libvirt()
        .checked(
            idle,
            d ->
                d.snapshotCreateXML("<domainsnapshot><name>unexpected</name></domainsnapshot>")
                    .free());
    probe = List.of("false");
    var failure =
        assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    assertTrue(failure.getMessage().contains("snapshot"));
    assertEquals(idle, service.find(idle.id()).lease());
  }

  private Lease secondGuest(long created, long expires) {
    return new Lease(
        "sb-" + "de".repeat(16),
        pending.owner(),
        pending.session(),
        pending.pool(),
        pending.network(),
        pending.os(),
        pool.profile().addresses().get(1),
        1,
        1024,
        10,
        created,
        expires,
        null);
  }

  @Test
  void expiredGuestCannotSatisfyTheTargetWhenTheNextGuestFinishesWarming() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    var expiry = Instant.ofEpochSecond(idle.expires());
    var now = new AtomicReference<>(expiry.minusSeconds(60));
    pending =
        secondGuest(
            now.get().getEpochSecond(), now.get().plus(pool.specs().ttl()).getEpochSecond());
    try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
      clock.when(Instant::now).thenAnswer(call -> now.get());
      doAnswer(
              call -> {
                Files.writeString(pin(pending), "pin");
                now.set(expiry);
                return null;
              })
          .when(service)
          .ready(pending);
      var failure = assertThrows(IllegalStateException.class, () -> pool.fill(service, 2, false));
      assertTrue(failure.getMessage().contains("Insufficient remaining lifetime"));
      assertEquals("expired", SandboxCli.view(service.find(idle.id())).get("status"));
      assertEquals(pending.id(), pool.acquire(service, Duration.ZERO).id());
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 10})
  void releaseOrderAndMinimumLifetimeProtectEachLease(long minimum) throws Exception {
    var other = secondGuest(pending.created(), pending.created() + 300);
    doAnswer(
            i -> {
              SandboxExtendIT.defineGuest(service.libvirt().connection(), pending);
              SandboxExtendIT.defineGuest(service.libvirt().connection(), other);
              return List.of(pending, other);
            })
        .when(service)
        .warm(any(), eq(false));
    var idle = service.lock(() -> pool.fill(service, 2, false));
    assertEquals(2, idle.size());
    assertNotEquals(idle.get(0).session(), idle.get(1).session());
    var first = service.lock(() -> pool.acquire(service, Duration.ofMinutes(minimum)));
    assertEquals(minimum == 0 ? other.id() : pending.id(), first.id());
    var second = service.lock(() -> pool.acquire(service, Duration.ZERO));
    assertEquals(minimum == 0 ? pending.id() : other.id(), second.id());
    assertNotEquals(first.session(), second.session());
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"image", "dns", "ipRange", "gateway", "guestKey", "host", "port", "cpuMode"})
  void changedProfileNeverClaimsAnEarlierReservation(String field) throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    var yaml = Files.readString(dir.resolve("pool.yml"));
    var replacement =
        switch (field) {
          case "image" -> yaml.replace("debian-13-genericcloud-amd64.qcow2", "replacement.qcow2");
          case "dns" -> yaml.replace("dns: [192.0.2.1]", "dns: [192.0.2.2]");
          case "ipRange" -> yaml.replace("192.0.2.19/24", "192.0.2.20/24");
          case "gateway" -> yaml.replace("gateway: 192.0.2.1", "gateway: 192.0.2.2");
          case "guestKey" -> yaml.replace("/keys/guest", "/keys/other");
          case "cpuMode" -> yaml + "\ncpuMode: host-passthrough\n";
          case "host" -> yaml.replace("hv.example.com", "other.example.com");
          default -> yaml.replace("port: 22", "port: 2222");
        };
    var profile = SandboxProfile.load(Files.writeString(dir.resolve("updated.yml"), replacement));
    var changed = new WarmPool(profile, pool.os(), profile.defaults());
    assertThrows(IllegalStateException.class, () -> changed.acquire(service, Duration.ZERO));
    assertEquals(idle, service.find(idle.id()).lease());
  }

  @Test
  void previewAndRefillOnlyRequestTheMissingCountForTheSameOriginalTtl() throws Exception {
    var existing = pool.fill(service, 1, false).get(0);
    doReturn(List.of()).when(service).warm(any(), eq(true));
    pool.fill(service, 2, true);
    var shorter =
        new WarmPool(
            pool.profile(), pool.os(), pool.profile().resolve(pool.os(), null, null, null, "10m"));
    shorter.fill(service, 2, true);
    verify(service).warm(new SandboxService.Request(pool.os(), pool.specs(), 1, null), true);
    verify(service).warm(new SandboxService.Request(pool.os(), shorter.specs(), 2, null), true);
    pending = secondGuest(existing.created(), existing.expires());
    var added = pool.fill(service, 2, false);
    assertEquals(List.of(pending.id()), added.stream().map(Lease::id).toList());
    assertEquals(existing, service.find(existing.id()).lease());
    assertTrue(pool.fill(service, 2, false).isEmpty());
    assertEquals(existing.id(), pool.acquire(service, Duration.ZERO).id());
    assertEquals(pending.id(), pool.acquire(service, Duration.ZERO).id());
  }

  @Test
  void stoppedDuringReadinessNeverGetsAnAssignedSession() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    doAnswer(
            call -> {
              service.libvirt().checked(idle, domain -> domain.destroy());
              return Duration.ofSeconds(10);
            })
        .when(service)
        .remaining(idle);

    var failure =
        assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    assertEquals("Reserved guest stopped", failure.getMessage());
    assertEquals(new SandboxStore.Entry(idle, false), service.find(idle.id()));
  }

  @Test
  void lifetimeFallsBelowMinimumBeforeMetadataWriteAndLeaseStaysAvailable() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    var minimum = Duration.ofMinutes(5);
    var cutoff = Instant.ofEpochSecond(idle.expires()).minus(minimum);
    var now = new AtomicReference<>(cutoff.minusSeconds(1));
    try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS)) {
      clock.when(Instant::now).thenAnswer(call -> now.get());
      doAnswer(
              call -> {
                now.set(cutoff);
                return Duration.ofSeconds(10);
              })
          .when(service)
          .remaining(idle);

      var failure = assertThrows(IllegalStateException.class, () -> pool.acquire(service, minimum));
      assertTrue(failure.getMessage().contains("Insufficient remaining lifetime"));
      assertEquals(idle, service.find(idle.id()).lease());
      assertEquals(idle.id(), pool.acquire(service, minimum.minusSeconds(1)).id());
    }
  }

  @Test
  void lifetimeFallsBelowMinimumAfterCommitAndGuestIsRetainedOnlyOnce() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    var minimum = Duration.ofMinutes(5);
    var cutoff = Instant.ofEpochSecond(idle.expires()).minus(minimum);
    var now = new AtomicReference<>(cutoff.minusSeconds(1));
    var stderr = System.err;
    var bytes = new ByteArrayOutputStream();
    try (var clock = mockStatic(Instant.class, CALLS_REAL_METHODS);
        var store = mockStatic(SandboxStore.class, CALLS_REAL_METHODS);
        var events = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      clock.when(Instant::now).thenAnswer(call -> now.get());
      store
          .when(() -> SandboxStore.writeLease(any(), eq(idle), any()))
          .thenAnswer(
              call -> {
                call.callRealMethod();
                now.set(cutoff);
                return null;
              });
      System.setErr(events);
      var failure = assertThrows(IllegalStateException.class, () -> pool.acquire(service, minimum));
      assertTrue(failure.getMessage().contains("Insufficient remaining lifetime"));
      assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    } finally {
      System.setErr(stderr);
    }

    var assigned = service.store.runningGuest(idle.id());
    assertFalse(assigned.reserved());
    assertEquals(idle.withSession(assigned.session()), assigned);
    var lines = bytes.toString(StandardCharsets.UTF_8).lines().toList();
    assertEquals(1, lines.size());
    var event = new ObjectMapper().readTree(lines.get(0));
    assertEquals("retained", event.path("event").asText());
    assertEquals(assigned.id(), event.path("id").asText());
    assertEquals(assigned.session(), event.path("session").asText());
  }

  @Test
  void unexpectedLeaseDuringFillPreservesThePublishedGuestAndSkipsFurtherReadiness()
      throws Exception {
    var ordinary = SandboxCliTest.L;
    doAnswer(
            call -> {
              SandboxExtendIT.defineGuest(service.libvirt().connection(), pending);
              return List.of(pending, ordinary);
            })
        .when(service)
        .warm(any(), eq(false));

    var errors = runCli(1, "warm --count 2");
    assertEquals(2, errors.size());
    assertEquals("retained", errors.get(0).path("event").asText());
    assertEquals(ordinary.id(), errors.get(0).path("id").asText());
    assertEquals("Unexpected pool lease", errors.get(1).path("message").asText());
    verify(service).ready(pending);
    verify(service, never()).ready(ordinary);
    assertEquals(pending.id(), pool.acquire(service, Duration.ZERO).id());
  }

  @Test
  void cliPreviewsFillsAndClaimsAnIdleGuestWithOnePersistentIdentity() throws Exception {
    doReturn(List.of(pending)).when(service).warm(any(), eq(true));
    var plan = runCli(0, "warm --dry-run").get(0);
    assertEquals(1, plan.size());
    assertEquals("planned", plan.at("/0/status").asText());
    verify(service).warm(new SandboxService.Request(pool.os(), pool.specs(), 1, null), true);
    verify(service, never()).ready(any());
    assertTrue(service.list().isEmpty());

    var added = runCli(0, "warm").get(0);
    assertEquals(1, added.size());
    assertEquals("warm", added.at("/0/status").asText());
    assertEquals(pending.id(), added.at("/0/id").asText());
    assertNotEquals(pending.session(), added.at("/0/session").asText());
    var fullPool = runCli(0, "warm --dry-run").get(0);
    assertTrue(fullPool.isArray());
    assertTrue(fullPool.isEmpty());
    var tooShort = runCli(1, "acquire --ttl 2h");
    assertEquals("failed", tooShort.get(0).path("error").asText());
    assertEquals(added.at("/0/session").asText(), service.find(pending.id()).lease().session());

    var guest = runCli(0, "acquire --ttl 15m").get(0);
    assertTrue(guest.isObject());
    assertEquals("ready", guest.path("status").asText());
    assertEquals(pending.id(), guest.path("id").asText());
    assertEquals(added.at("/0/expiresAt"), guest.path("expiresAt"));
    assertNotEquals(added.at("/0/session"), guest.path("session"));
    assertEquals(
        service.store.runningGuest(pending.id()).session(), guest.path("session").asText());
    var rejected = runCli(1, "acquire");
    assertEquals(1, rejected.size());
    assertEquals("failed", rejected.get(0).path("error").asText());
    assertTrue(rejected.get(0).path("message").asText().contains("No matching warm guests"));
    verify(service, times(6)).lock(any());
    verify(service).warm(any(), eq(false));
    verify(service, never()).provision(any(), anyBoolean());
  }

  private List<JsonNode> runCli(int status, String command) throws Exception {
    var stdout = System.out;
    var stderr = System.err;
    var output = new ByteArrayOutputStream();
    var errors = new ByteArrayOutputStream();
    doNothing().when(service).close();
    try (var clients =
            mockConstruction(
                SandboxCli.class,
                withSettings().defaultAnswer(CALLS_REAL_METHODS),
                (cli, ctx) -> doReturn(service).when(cli).service(any()));
        var out = new PrintStream(output, true, StandardCharsets.UTF_8);
        var err = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
      System.setOut(out);
      System.setErr(err);
      var args = new ArrayList<>(List.of("--profile", dir.resolve("pool.yml").toString()));
      args.addAll(List.of(command.split(" ")));
      args.addAll(List.of("--os", pool.os()));
      assertEquals(
          status,
          SandboxCli.execute(args.toArray(String[]::new)),
          errors.toString(StandardCharsets.UTF_8));
      verify(clients.constructed().get(0)).service(pool.profile());
    } finally {
      System.setOut(stdout);
      System.setErr(stderr);
      doCallRealMethod().when(service).close();
    }
    assertEquals(0, (status == 0 ? errors : output).size());
    var lines = (status == 0 ? output : errors).toString(StandardCharsets.UTF_8).lines().toList();
    if (status == 0) assertEquals(1, lines.size());
    var parsed = new ArrayList<JsonNode>();
    var json = new ObjectMapper();
    for (var line : lines) parsed.add(json.readTree(line));
    return parsed;
  }
}
