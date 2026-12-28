package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.mockito.MockedStatic;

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
          70,
          null);

  @Test
  void allocationRespectsOtherOwnersAndPrefixChanges() throws Exception {
    var p = SandboxProfile.load(Path.of(FILE));
    var used = List.of(new SandboxStore.Entry(L, false));
    assertEquals(List.of("192.0.2.11/24"), SandboxService.allocate(p, used, 1));
    assertThrows(IllegalArgumentException.class, () -> SandboxService.allocate(p, used, 2));
    assertThrows(IllegalArgumentException.class, () -> SandboxService.allocate(p, used, 0));
  }

  @Test
  void repeatedExtensionsCannotExceedTheOriginalLifetimeLimit() {
    var max = Duration.ofMinutes(2);
    var extended = L.extend(Duration.ofSeconds(45), max).extend(Duration.ofSeconds(15), max);
    assertEquals(130, extended.expires());
    assertEquals(L.created(), extended.created());
    assertTrue(extended.includes(L));
    assertThrows(IllegalArgumentException.class, () -> extended.extend(Duration.ofSeconds(1), max));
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
  @ValueSource(strings = {"invalid", "0s", "8d", "7d"})
  void capabilitiesValidatesTimeoutBeforeAndAfterCommandWithoutConnecting(String timeout)
      throws Exception {
    var stdout = System.out;
    var stderr = System.err;
    var output = new ByteArrayOutputStream();
    var errors = new ByteArrayOutputStream();
    var mapper = new ObjectMapper();
    try (var services = mockConstruction(SandboxService.class);
        var out = new PrintStream(output, true, StandardCharsets.UTF_8);
        var err = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
      System.setOut(out);
      System.setErr(err);
      for (String pattern : List.of("capabilities --timeout %s", "--timeout %s capabilities")) {
        String args = "-f " + FILE + " " + pattern.formatted(timeout);
        int status = SandboxCli.execute(args.split(" "));
        assertTrue(services.constructed().isEmpty());
        if (timeout.equals("7d")) {
          assertEquals(0, status);
          assertTrue(mapper.readTree(output.toByteArray()).has("commands"));
          assertEquals(0, errors.size());
        } else {
          assertEquals(2, status);
          assertEquals(0, output.size());
          assertEquals(1, errors.toString(StandardCharsets.UTF_8).lines().count());
          var error = mapper.readTree(errors.toByteArray());
          assertEquals("invalid_request", error.path("error").asText());
          assertTrue(error.path("message").asText().contains("--timeout"));
        }
        output.reset();
        errors.reset();
      }
    } finally {
      System.setOut(stdout);
      System.setErr(stderr);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "extend sb-123 --ttl 10s",
        "extend sb-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa --ttl 0s",
        "extend sb-aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
        "destroy sb-123 -- --dry-run",
        "create --os debian-13 -- --dry-run",
        "gc -- --apply",
        "destroy",
        "--join",
        "create --os debian-13 --cpu 512",
        "gc --purge-disks",
        "create --os unknown",
        "create --os debian-13 --name client --count 2",
        "create --os debian-13 --name bad<name",
        "create --os debian-13 --name=",
        "create --os debian-13 --names=",
        "create --os debian-13 --names db,",
        "create --os debian-13 --names db,,api",
        "create --os debian-13 --names db,db",
        "create --os debian-13 --names db,bad/name",
        "create --os debian-13 --names db,api --count 3",
        "create --os debian-13 --names db,api --name db",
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

  static SandboxProfile profile(Path dir) throws Exception {
    var key = Files.createFile(dir.resolve("identity"));
    Files.writeString(dir.resolve("identity.pub"), "ssh-ed25519 AQID");
    Path config =
        Files.writeString(
            dir.resolve("lab.yml"),
            Files.readString(Path.of(FILE)).replace("/keys/guest", key.toString()));
    return SandboxProfile.load(config);
  }

  static Connect connect(MockedStatic<Hypervisor> hypervisor) throws Exception {
    var conn = mock(Connect.class);
    var pool = mock(org.libvirt.StoragePool.class);
    var info = mock(org.libvirt.StoragePoolInfo.class);
    info.available = 100L << 30;
    when(conn.listAllDomains(0)).thenReturn(new Domain[0]);
    when(conn.getFreeMemory()).thenReturn(8L << 30);
    when(conn.storagePoolLookupByName(anyString())).thenReturn(pool);
    when(pool.getInfo()).thenReturn(info);
    hypervisor
        .when(() -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
        .thenReturn(conn);
    return conn;
  }

  @Test
  void namedGroupSharesSessionInInputOrder(@org.junit.jupiter.api.io.TempDir Path dir)
      throws Exception {
    var profile = profile(dir);
    var request =
        new SandboxService.Request("debian-13", profile.defaults(), 2, null, List.of("db", "api"));
    try (var hypervisor = mockStatic(Hypervisor.class);
        var provisioners = mockConstruction(Provisioner.class)) {
      connect(hypervisor);
      try (var service = new SandboxService(profile, dir, Duration.ofMinutes(1))) {
        for (boolean preview : List.of(true, false)) {
          var leases = service.provision(request, preview);
          assertEquals(request.labels(), leases.stream().map(Lease::name).toList());
          assertEquals(leases.get(0).session(), leases.get(1).session());
          assertNotEquals(leases.get(0).id(), leases.get(1).id());
        }
      }
    }
  }

  @Test
  void namesInferCountAndAcceptMatchingCount() throws Exception {
    try (var services =
        mockConstruction(
            SandboxService.class,
            (s, c) -> {
              when(s.lock(any()))
                  .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
              when(s.provision(any(), eq(true))).thenReturn(List.of(L, L));
            })) {
      String args = "-f " + FILE + " create --os debian-13 --dry-run --names db,api";
      for (String suffix : List.of("", " --count 2"))
        assertEquals(0, SandboxCli.execute((args + suffix).split(" ")));
      for (var service : services.constructed())
        verify(service)
            .provision(
                argThat(
                    request ->
                        request.count() == 2 && request.labels().equals(List.of("db", "api"))),
                eq(true));
    }
  }

  @Test
  void nameSurvivesLookupAndReset(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
    var profile = profile(dir);
    var request = new SandboxService.Request("debian-13", profile.defaults(), 1, "client");
    try (var hypervisor = mockStatic(Hypervisor.class);
        var provisioners = mockConstruction(Provisioner.class)) {
      var conn = connect(hypervisor);
      try (var service = spy(new SandboxService(profile, dir, Duration.ofMinutes(1)))) {
        var original = service.provision(request, false).get(0);
        var created = original.extend(Duration.ofMinutes(5), profile.limits().maxTtl());
        assertEquals("client", SandboxCli.view(created, "ready").get("name"));
        var domain = mock(Domain.class);
        when(domain.getUUIDString()).thenReturn(created.uuid());
        when(domain.isPersistent()).thenReturn(1);
        when(domain.getXMLDesc(anyInt()))
            .thenReturn(
                "<domain><name>%s</name><uuid>%s</uuid>%s</domain>"
                    .formatted(created.id(), created.uuid(), created.metadata()));
        when(conn.domainLookupByUUIDString(created.uuid())).thenReturn(domain);
        when(conn.listAllDomains(0)).thenReturn(new Domain[] {domain});
        assertEquals("client", SandboxCli.view(service.list().get(0)).get("name"));
        assertEquals("client", SandboxCli.view(service.find(created.id())).get("name"));
        doNothing().when(service).remove(created);
        service.removeAfterRun(original);
        verify(service).remove(created);
        var replacement = service.reset(created.id());
        assertNotEquals(created.id(), replacement.id());
        assertEquals("client", replacement.name());
        assertEquals(created.expires(), replacement.expires());
        assertEquals(created.created(), replacement.created());
        assertEquals(created.session(), replacement.session());
      }
    }
  }

  @Test
  void destroySessionIgnoresAnotherOwner(@org.junit.jupiter.api.io.TempDir Path dir)
      throws Exception {
    var profile = profile(dir);
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      var conn = connect(hypervisor);
      var foreign = mock(Domain.class);
      when(foreign.getUUIDString()).thenReturn(L.uuid());
      when(foreign.isPersistent()).thenReturn(1);
      var metadata = L.metadata().replace("pool=\"images\"", "pool=\"" + profile.pool() + "\"");
      when(foreign.getXMLDesc(anyInt()))
          .thenReturn(
              "<domain><name>%s</name><uuid>%s</uuid>%s</domain>"
                  .formatted(L.id(), L.uuid(), metadata));
      when(conn.listAllDomains(0)).thenReturn(new Domain[] {foreign});
      try (var service = new SandboxService(profile, dir, Duration.ofMinutes(1))) {
        assertEquals(1, service.store.all().size());
        var selection = new SandboxCleanup.Targets(List.of(), L.session());
        assertEquals(0, new SandboxCleanup(service).destroy(selection, false));
        verify(conn, never()).domainLookupByUUIDString(anyString());
      }
    }
  }

  @Test
  void previewFailureCannotEnterRollback(@org.junit.jupiter.api.io.TempDir Path dir)
      throws Exception {
    var profile = profile(dir);
    try (var hypervisor = mockStatic(Hypervisor.class);
        var provisioners =
            mockConstruction(
                Provisioner.class,
                (p, c) -> {
                  if (c.getCount() == 2)
                    doThrow(new IllegalStateException("conflict"))
                        .when(p)
                        .preflight(anyString(), anyString(), anyString(), anyInt());
                })) {
      var conn = connect(hypervisor);
      try (var service = new SandboxService(profile, dir, Duration.ofMinutes(1))) {
        assertThrows(
            IllegalStateException.class,
            () ->
                service.provision(
                    new SandboxService.Request("debian-13", profile.defaults(), 2, null), true));
        assertEquals(2, provisioners.constructed().size());
        verify(conn, never()).domainLookupByUUIDString(anyString());
      }
    }
  }
}
