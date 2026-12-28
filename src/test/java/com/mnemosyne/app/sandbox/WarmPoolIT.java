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
import org.libvirt.Connect;
import org.libvirt.LibvirtException;
import org.mockito.MockedStatic;

class WarmPoolIT {
  @TempDir Path dir;
  private SandboxService service;
  private MockedStatic<Hypervisor> hypervisor;
  private WarmPool pool;
  private Lease pending;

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
    doNothing().when(service).ready(any());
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
    assertTrue(pool.fill(service, 1, false).isEmpty());
    assertThrows(IllegalStateException.class, () -> service.store.runningGuest(idle.id()));
    assertThrows(IllegalStateException.class, () -> service.usable(idle.id()));
    assertThrows(IllegalStateException.class, () -> service.reset(idle.id()));
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ofHours(1)));
    assertThrows(IOException.class, () -> pool.acquire(service, Duration.ZERO));
    Files.writeString(dir.resolve(idle.id() + ".known_hosts"), "pin");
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
}
