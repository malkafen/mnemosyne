package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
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
    service.store.checked(idle, d -> SandboxStore.writeLease(d, idle, changed));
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
    service.store.checked(idle, d -> d.destroy());
    assertEquals("stopped", SandboxCli.view(service.find(idle.id())).get("status"));
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
  }

  @Test
  void snapshotBlocksAClaimBeforeTheSshProbe() throws Exception {
    var idle = pool.fill(service, 1, false).get(0);
    service.store.checked(
        idle,
        d ->
            d.snapshotCreateXML("<domainsnapshot><name>unexpected</name></domainsnapshot>").free());
    probe = List.of("false");
    var failure =
        assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    assertTrue(failure.getMessage().contains("snapshot"));
    assertEquals(idle, service.find(idle.id()).lease());
  }

  @ParameterizedTest
  @ValueSource(longs = {0, 10})
  void releaseOrderAndMinimumLifetimeProtectEachLease(long minimum) throws Exception {
    var other =
        new Lease(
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
            pending.created(),
            pending.created() + 300,
            null);
    doAnswer(
            i -> {
              SandboxExtendIT.defineGuest(service.store.connection(), pending);
              SandboxExtendIT.defineGuest(service.store.connection(), other);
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
  void previewOnlyRequestsTheMissingCountForTheSameOriginalTtl() throws Exception {
    var existing = pool.fill(service, 1, false).get(0);
    doReturn(List.of()).when(service).warm(any(), eq(true));
    pool.fill(service, 2, true);
    var shorter =
        new WarmPool(
            pool.profile(), pool.os(), pool.profile().resolve(pool.os(), null, null, null, "10m"));
    shorter.fill(service, 2, true);
    verify(service).warm(new SandboxService.Request(pool.os(), pool.specs(), 1, null), true);
    verify(service).warm(new SandboxService.Request(pool.os(), shorter.specs(), 2, null), true);
    assertEquals(existing, service.find(existing.id()).lease());
  }
}
