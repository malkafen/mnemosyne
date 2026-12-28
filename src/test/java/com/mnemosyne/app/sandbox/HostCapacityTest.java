package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.*;

class HostCapacityTest {
  private static final String CAPS =
      """
      <capabilities>
        <host><cpu><feature name='avx2'/></cpu></host>
        <guest><arch name='x86_64'><domain type='kvm'/></arch></guest>
      </capabilities>
      """;

  @ParameterizedTest
  @ValueSource(strings = {"aarch64", "qemu", "guest-only feature", "partial flag"})
  void requiresExactGuestArchitectureAndAdvertisedHostFeatures(String mismatch) throws Exception {
    var caps =
        switch (mismatch) {
          case "aarch64" -> CAPS.replace("x86_64", "aarch64");
          case "qemu" -> CAPS.replace("kvm", "qemu");
          case "guest-only feature" -> CAPS.replace("host>", "guest>");
          default -> CAPS.replace("avx2", "avx2plus");
        };
    var conn = mock(Connect.class);
    when(conn.getCapabilities()).thenReturn(caps);
    assertThrows(
        IllegalStateException.class, () -> HostCapacity.checkCapabilities(conn, List.of("avx2")));
  }

  @Test
  void fitsAtBothReservesAndSubtractsOnlyActiveVcpus() throws Exception {
    var conn = mock(Connect.class);
    var profile = mock(SandboxProfile.class);
    var store = new SandboxStore(conn, "ci", "images", "net");
    var pool = mock(StoragePool.class);
    var node = new NodeInfo();
    node.cpus = 5;
    when(conn.nodeInfo()).thenReturn(node);
    when(conn.getCapabilities()).thenReturn(CAPS);
    when(conn.storagePoolLookupByName("images")).thenReturn(pool);
    var live = mock(Domain.class);
    var stopped = mock(Domain.class);
    when(conn.listAllDomains(0)).thenReturn(new Domain[] {live, stopped});
    when(live.isActive()).thenReturn(1);
    var info = new DomainInfo();
    info.nrVirtCpu = 3;
    when(live.getInfo()).thenReturn(info);
    var storage = mock(StoragePoolInfo.class);
    storage.available = 11L << 30;
    when(pool.getInfo()).thenReturn(storage);
    when(conn.getFreeMemory()).thenReturn(2L << 30, (2L << 30) - 1, 2L << 30);
    var specs = new SandboxProfile.Specs(2, 1024, 10, Duration.ofMinutes(1));
    var capacity = HostCapacity.read(store, profile, List.of());
    assertEquals(new HostCapacity(2, 1024, 10), capacity);
    assertEquals(1, capacity.fit(specs));
    assertEquals(0, HostCapacity.read(store, profile, List.of()).fit(specs));
    storage.available--;
    assertEquals(0, HostCapacity.read(store, profile, List.of()).fit(specs));
    verify(stopped, never()).getInfo();
    verify(live, times(3)).free();
    verify(stopped, times(3)).free();
    verify(pool, times(3)).free();
  }
}
