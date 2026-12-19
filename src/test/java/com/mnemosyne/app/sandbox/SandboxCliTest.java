package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SandboxCliTest {
  static final String FILE = "configs/sandbox.example.yml";
  static final Lease L =
      new Lease(
          "sb-" + "b".repeat(32),
          "ci",
          "job",
          "images",
          "lab-net",
          "debian-13",
          "192.0.2.10/25",
          1,
          1024,
          10,
          10,
          70);

  @Test
  void allocationRespectsOtherOwnersAndPrefixChanges() throws Exception {
    var p = SandboxProfile.load(Path.of(FILE));
    var used = List.of(new SandboxStore.Entry(L, false));
    assertEquals(List.of("192.0.2.11/24"), SandboxService.allocate(p, used, 1));
    assertThrows(IllegalArgumentException.class, () -> SandboxService.allocate(p, used, 2));
    assertThrows(IllegalArgumentException.class, () -> SandboxService.allocate(p, used, 0));
  }

  @Test
  void boundedByExpiry() {
    assertEquals(
        Duration.ofSeconds(1),
        SandboxService.bounded(Duration.ofMinutes(2), L, Instant.ofEpochSecond(69)));
    assertThrows(
        IllegalStateException.class,
        () -> SandboxService.bounded(Duration.ofMinutes(2), L, Instant.ofEpochSecond(70)));
  }

  @Test
  void capabilitiesWithoutHostAccess() {
    assertEquals(0, SandboxCli.execute("capabilities", "-f", FILE, "--json"));
    assertFalse(SandboxCli.json(SandboxCli.view(L, "running")).contains("key"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "destroy sb-123 -- --dry-run",
        "create --os debian-13 -- --dry-run",
        "gc -- --apply",
        "destroy",
        "--join",
        "create --os debian-13 --cpu 512",
        "gc --purge-disks",
        "create --os unknown",
        "list --timeout 0s",
        "capabilities extra"
      })
  void rejectsBeforeContact(String args) {
    try (var mocked = mockConstruction(SandboxService.class)) {
      assertEquals(2, SandboxCli.execute(("-f " + FILE + " " + args).split(" ")));
      assertTrue(mocked.constructed().isEmpty());
    }
  }

  @Test
  void gcPreviewAndApplyAreDifferent() throws Exception {
    try (var mocked =
        mockConstruction(
            SandboxService.class,
            (s, c) -> {
              when(s.list()).thenReturn(List.of(new SandboxStore.Entry(L, true)));
              when(s.lock(any()))
                  .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
            })) {
      assertEquals(0, SandboxCli.execute("gc", "-f", FILE));
      verify(mocked.constructed().get(0), never()).remove(any());
      assertEquals(0, SandboxCli.execute("gc", "-f", FILE, "--apply"));
      verify(mocked.constructed().get(1)).remove(L);
    }
  }

  @Test
  void previewFailureCannotEnterRollback(@org.junit.jupiter.api.io.TempDir Path dir)
      throws Exception {
    var key = Files.createFile(dir.resolve("identity"));
    Files.writeString(dir.resolve("identity.pub"), "ssh-ed25519 AQID");
    Path config =
        Files.writeString(
            dir.resolve("lab.yml"),
            Files.readString(Path.of(FILE)).replace("/keys/guest", key.toString()));
    var profile = SandboxProfile.load(config);
    var conn = mock(org.libvirt.Connect.class);
    var pool = mock(org.libvirt.StoragePool.class);
    var info = mock(org.libvirt.StoragePoolInfo.class);
    info.available = 100L << 30;
    when(conn.listAllDomains(0)).thenReturn(new org.libvirt.Domain[0]);
    when(conn.getFreeMemory()).thenReturn(8L << 30);
    when(conn.storagePoolLookupByName(anyString())).thenReturn(pool);
    when(pool.getInfo()).thenReturn(info);
    try (var hypervisor = mockStatic(com.mnemosyne.app.libvirt.Hypervisor.class);
        var provisioners =
            mockConstruction(
                Provisioner.class,
                (p, c) -> {
                  if (c.getCount() == 2)
                    doThrow(new IllegalStateException("conflict"))
                        .when(p)
                        .preflight(anyString(), anyString(), anyString(), anyInt());
                })) {
      hypervisor
          .when(
              () ->
                  com.mnemosyne.app.libvirt.Hypervisor.connect(
                      anyString(), anyString(), anyString(), anyInt(), eq(false)))
          .thenReturn(conn);
      try (var service = new SandboxService(profile, dir, Duration.ofMinutes(1))) {
        assertThrows(
            IllegalStateException.class,
            () -> service.provision("debian-13", profile.defaults(), 2, true));
        assertEquals(2, provisioners.constructed().size());
        verify(conn, never()).domainLookupByUUIDString(anyString());
      }
    }
  }
}
