package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.IOException;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.yaml.snakeyaml.Yaml;

class SandboxLabTest {
  @TempDir Path dir;
  private static final String LAB = "configs/lab.example.yml";
  private static final String PROFILE = SandboxCliTest.FILE;

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        "sandboxes: {}",
        "sandboxes: null",
        "sandboxes: {app: null}",
        "sandboxes: {app: {os: debian-13}, app: {os: debian-13}}",
        "sandboxes: {app: {os: debian-13}, APP: {os: debian-13}}",
        "sandboxes: {app: {os: debian-13, ram: '512'}}",
        "sandboxes: {app: {os: debian-13, cpu: 99}}",
        "sandboxes: {app: {os: debian-13, gateway: mynet}}",
        "sandboxes: {app: {os: debian-13, ttl: 10d}}",
        "sandboxes: {app: {os: debian-13, ram: null}}",
        "sandboxes: {app: {os: other}}",
        "sandboxes: {app: {}}",
        "sandboxes: {bad_name: {os: debian-13}}",
        "sandboxes: {localhost: {os: debian-13}}",
        "sandboxes: {app: {os: debian-13}}\n---\n{}",
        "sandboxes: {a: {os: debian-13}, b: {os: debian-13}, c: {os: debian-13}}"
      })
  void invalidLabNeverConnects(String text) throws Exception {
    var file = Files.writeString(dir.resolve("test.yml"), text);
    try (var services = mockConstruction(SandboxService.class)) {
      assertEquals(2, SandboxCli.execute("up", "-f", file.toString(), "--profile", PROFILE));
      assertTrue(services.constructed().isEmpty());
    }
  }

  @Test
  void fileAndProfileAreIndependentAndPreviewDoesNotProbe() throws Exception {
    try (var services =
        mockConstruction(
            SandboxService.class,
            (s, c) -> {
              when(s.lock(any()))
                  .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
              when(s.lab(any(), eq(true))).thenReturn(List.of(SandboxCliTest.L));
            })) {
      assertEquals(0, SandboxCli.execute("up", "-f", LAB, "--profile", PROFILE, "--dry-run"));
      assertEquals(0, SandboxCli.execute("-f", PROFILE, "up", "--file", LAB, "--dry-run"));
      assertEquals(2, SandboxCli.execute("up", "--profile", PROFILE));
      assertEquals(2, SandboxCli.execute("down"));
      assertEquals(
          2, SandboxCli.execute("exec", "--name", "app", SandboxCliTest.L.id(), "--", "true"));
      assertEquals(
          2, SandboxCli.execute("exec", "--name", "app", "--session", "job", "--", "true"));
      assertEquals(2, services.constructed().size());
      for (var s : services.constructed()) {
        verify(s).lab(argThat(r -> r.size() == 2 && r.get(0).name().equals("database")), eq(true));
        verify(s, never()).ready(any());
      }
    }
  }

  @Test
  void allRolesPreflightBeforeBootAndReceiveTheSameHosts() throws Exception {
    var profile = SandboxCliTest.profile(dir);
    var roles = SandboxLab.load(Path.of(LAB), profile);
    try (var hypervisor = mockStatic(Hypervisor.class);
        var provisioners = mockConstruction(Provisioner.class)) {
      SandboxCliTest.connect(hypervisor);
      try (var service = new SandboxService(profile, dir, Duration.ofMinutes(1))) {
        var leases = service.lab(roles, false);
        var first = leases.get(0);
        var second = leases.get(1);
        assertEquals("database", first.name());
        assertEquals(2048, first.ram());
        assertEquals("backend", second.name());
        assertEquals(2, second.cpu());
        assertEquals(12, second.disk());
        assertEquals(first.session(), second.session());
        assertNotEquals(first.ip(), second.ip());
        var db = provisioners.constructed().get(0);
        var app = provisioners.constructed().get(1);
        var order = inOrder(db, app);
        var seed = ArgumentCaptor.forClass(Seed.class);
        order.verify(db).preflight(eq(first.id()), anyString(), anyString(), eq(10));
        order.verify(app).preflight(eq(second.id()), anyString(), anyString(), eq(12));
        order.verify(db).create(seed.capture(), anyString(), anyString(), any());
        order.verify(app).create(seed.capture(), anyString(), anyString(), any());
        for (Seed data : seed.getAllValues()) {
          Map<String, List<Map<String, Object>>> yaml = new Yaml().load(data.userData());
          assertTrue(data.userData().contains("usermod -aG kvm admin"));
          var hosts = yaml.get("write_files").get(1);
          assertEquals("/etc/hosts", hosts.get("path"));
          assertEquals(true, hosts.get("append"));
          assertEquals(
              first.ip() + " database\n" + second.ip() + " backend\n", hosts.get("content"));
        }
        var entry = new SandboxStore.Entry(first, true);
        assertEquals(first.id(), SandboxLab.resolve(List.of(entry), "database"));
        assertThrows(
            IllegalArgumentException.class,
            () -> SandboxLab.resolve(List.of(entry, entry), "database"));
        assertThrows(
            IllegalArgumentException.class, () -> SandboxLab.resolve(List.of(entry), "missing"));
      }
    }
  }

  @Test
  void checksTotalRamBeforeCreatingAnyGuest() throws Exception {
    var profile = SandboxCliTest.profile(dir);
    try (var hypervisor = mockStatic(Hypervisor.class);
        var provisioners = mockConstruction(Provisioner.class)) {
      var conn = SandboxCliTest.connect(hypervisor);
      when(conn.getFreeMemory()).thenReturn(3L << 30);
      try (var s = new SandboxService(profile, dir, Duration.ofMinutes(1))) {
        var roles = SandboxLab.load(Path.of(LAB), profile);
        assertThrows(IllegalStateException.class, () -> s.lab(roles, false));
        assertTrue(provisioners.constructed().isEmpty());
      }
    }
  }

  @Test
  void failedPreflightOfLastRoleBlocksEveryBoot() throws Exception {
    var profile = SandboxCliTest.profile(dir);
    try (var hypervisor = mockStatic(Hypervisor.class);
        var provisioners =
            mockConstruction(
                Provisioner.class,
                (p, c) -> {
                  if (c.getCount() == 2)
                    doThrow(new IllegalStateException("Missing image"))
                        .when(p)
                        .preflight(anyString(), anyString(), anyString(), anyInt());
                })) {
      SandboxCliTest.connect(hypervisor);
      try (var s = new SandboxService(profile, dir, Duration.ofMinutes(1))) {
        var roles = SandboxLab.load(Path.of(LAB), profile);
        assertThrows(IllegalStateException.class, () -> s.lab(roles, false));
        assertEquals(2, provisioners.constructed().size());
        for (var p : provisioners.constructed())
          verify(p, never()).create(any(), anyString(), anyString(), any());
      }
    }
  }

  @Test
  void resetKeepsTheRoleAddressWhenALowerAddressIsFree() throws Exception {
    var profile = SandboxCliTest.profile(dir);
    try (var hypervisor = mockStatic(Hypervisor.class);
        var provisioners = mockConstruction(Provisioner.class)) {
      SandboxCliTest.connect(hypervisor);
      try (var s = spy(new SandboxService(profile, dir, Duration.ofMinutes(1)))) {
        var roles = SandboxLab.load(Path.of(LAB), profile);
        var old = s.lab(roles, true).get(1);
        doReturn(new SandboxStore.Entry(old, true)).when(s).find(old.id());
        doNothing().when(s).remove(old);
        var replacement = s.reset(old.id());
        assertEquals(old.ip(), replacement.ip());
        assertEquals(old.session(), replacement.session());
        assertEquals(old.name(), replacement.name());
        assertNotEquals(old.id(), replacement.id());
        var seed = ArgumentCaptor.forClass(Seed.class);
        verify(provisioners.constructed().get(2))
            .create(seed.capture(), anyString(), anyString(), any());
        assertEquals(List.of(old.ip() + " backend"), seed.getValue().hosts());
      }
    }
  }

  @Test
  void rollsBackOnlyCompletedGuestsOnCreateFailure() throws Exception {
    assertEquals(0, checkRollback(null).getSuppressed().length);
  }

  @Test
  void rollbackFailureIsSuppressedOnTheCreationError() throws Exception {
    var cleanup = new IOException("cleanup failed");
    assertArrayEquals(new Throwable[] {cleanup}, checkRollback(cleanup).getSuppressed());
  }

  private IOException checkRollback(IOException cleanup) throws Exception {
    var failure = new IOException("boot failed");
    var profile = SandboxCliTest.profile(dir);
    try (var hypervisor = mockStatic(Hypervisor.class);
        var provisioners =
            mockConstruction(
                Provisioner.class,
                (p, c) -> {
                  if (c.getCount() == 2)
                    doThrow(failure).when(p).create(any(), anyString(), anyString(), any());
                })) {
      SandboxCliTest.connect(hypervisor);
      try (var service = spy(new SandboxService(profile, dir, Duration.ofMinutes(1)))) {
        if (cleanup == null) doNothing().when(service).remove(any());
        else doThrow(cleanup).when(service).remove(any());
        var roles = SandboxLab.load(Path.of(LAB), profile);
        assertSame(failure, assertThrows(IOException.class, () -> service.lab(roles, false)));
        verify(service).remove(argThat(l -> "database".equals(l.name())));
        verify(service, times(1)).remove(any());
        return failure;
      }
    }
  }
}
