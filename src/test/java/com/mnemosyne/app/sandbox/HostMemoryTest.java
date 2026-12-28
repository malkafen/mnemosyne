package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Connect;

class HostMemoryTest {
  private static final String TOTAL = "MemTotal:        8192000 kB\n";
  private static final String VALID = TOTAL + "MemAvailable:    2097152 kB\n";

  @Test
  void convertsKiBWithoutRoundingUpOrCountingCacheTwice() {
    assertEquals(2048, HostMemory.parse(VALID).orElseThrow());
    assertEquals(2047, HostMemory.parse(VALID.replace("2097152", "2097151")).orElseThrow());
    assertEquals(0, HostMemory.parse(VALID.replace("2097152", "0")).orElseThrow());
    assertEquals(8000, HostMemory.parse(VALID.replace("2097152", "8192000")).orElseThrow());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "",
        "MemFree: 4096 kB",
        "MemAvailable: -1 kB",
        "MemAvailable: 8192001 kB",
        "MemAvailable: 100 MB",
        "MemAvailable: 18446744073709551616 kB",
        "MemAvailable: 1024 kB\nMemAvailable: 2048 kB",
        "MemAvailable: 4096 kB\nextra"
      })
  void rejectsUnreliableSamples(String text) {
    assertTrue(HostMemory.parse(TOTAL + text).isEmpty());
  }

  @Test
  void usesTheSelectedHostAndItsPinnedSshSettings(@TempDir Path dir) throws Exception {
    var profile = SandboxCliTest.profile(dir);
    var command = HostMemory.command(profile);
    assertEquals("ssh", command.get(0));
    assertTrue(
        command.containsAll(
            List.of(
                "-oBatchMode=yes", "-oIdentitiesOnly=yes", "-oStrictHostKeyChecking=yes", "-nTa")));
    assertEquals(profile.key(), command.get(command.indexOf("-i") + 1));
    assertEquals(Integer.toString(profile.port()), command.get(command.indexOf("-p") + 1));
    assertEquals(profile.user() + "@" + profile.host(), command.get(command.size() - 2));
    assertFalse(command.contains(profile.guestKey()));
    assertTrue(command.get(command.size() - 1).endsWith(" /proc/meminfo"));
  }

  @Test
  void requiresSuccessfulExitAndBoundsTheProbe() throws Exception {
    assertEquals(OptionalLong.of(2048), HostMemory.probe(List.of("printf", "%s", VALID), 2000));
    assertTrue(
        HostMemory.probe(List.of("sh", "-c", "printf '%s' \"$1\"; exit 7", "test", VALID), 2000)
            .isEmpty());
    assertTrue(HostMemory.probe(List.of("sleep", "10"), 50).isEmpty());
    assertTrue(HostMemory.probe(List.of("printf", "%s", VALID + "x".repeat(256)), 2000).isEmpty());
  }

  @Test
  void rechecksTheWholeBatchAgainstOneReserveBeforeBoot(@TempDir Path dir) throws Exception {
    var profile = SandboxCliTest.profile(dir);
    var request = new SandboxService.Request("debian-13", profile.defaults(), 2, null);
    long exact = 2L * profile.defaults().ram() + 1024;
    try (var hypervisor = mockStatic(Hypervisor.class);
        var memory = mockStatic(HostMemory.class);
        var provisioners = mockConstruction(Provisioner.class)) {
      var conn = SandboxCliTest.connect(hypervisor);
      memory.when(() -> HostMemory.availableMiB(conn, profile)).thenReturn(exact, exact - 1);
      try (var service = new SandboxService(profile, dir, Duration.ofSeconds(10))) {
        assertEquals(2, service.provision(request, true).size());
        assertThrows(IllegalStateException.class, () -> service.provision(request, false));
        assertEquals(2, provisioners.constructed().size());
        for (var provisioner : provisioners.constructed())
          verify(provisioner, never()).create(any(), any(), any(), any());
      }
    }
  }

  @Test
  void usesLibvirtForOtherDriversWithoutSsh() throws Exception {
    var conn = mock(Connect.class);
    when(conn.getType()).thenReturn("TEST");
    when(conn.getFreeMemory()).thenReturn((2L << 30) - 1);
    var profile = mock(SandboxProfile.class);
    assertEquals(2047, HostMemory.availableMiB(conn, profile));
    verifyNoInteractions(profile);
  }

  @Test
  void fallsBackOnUnavailableProbeAndPreservesInterrupts(@TempDir Path dir) throws Exception {
    var profile = SandboxCliTest.profile(dir);
    var conn = mock(Connect.class);
    when(conn.getType()).thenReturn("QEMU");
    when(conn.getFreeMemory()).thenReturn(1L << 30);
    var command = HostMemory.command(profile);
    try (var probe = mockStatic(HostMemory.class)) {
      probe.when(() -> HostMemory.command(profile)).thenReturn(command);
      probe.when(() -> HostMemory.availableMiB(conn, profile)).thenCallRealMethod();
      probe
          .when(() -> HostMemory.probe(command, 5000))
          .thenReturn(OptionalLong.of(2048), OptionalLong.of(0), OptionalLong.empty())
          .thenThrow(new IOException("unavailable"))
          .thenThrow(new InterruptedException());
      assertEquals(2048, HostMemory.availableMiB(conn, profile));
      assertEquals(0, HostMemory.availableMiB(conn, profile));
      verify(conn, never()).getFreeMemory();
      assertEquals(1024, HostMemory.availableMiB(conn, profile));
      assertEquals(1024, HostMemory.availableMiB(conn, profile));
      assertThrows(InterruptedException.class, () -> HostMemory.availableMiB(conn, profile));
      verify(conn, times(2)).getFreeMemory();
    }
  }
}
