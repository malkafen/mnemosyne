package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.*;

class SandboxPlacementTest {
  private static final String CAPS =
      """
    <capabilities>
      <host><cpu><feature name='avx2'/><feature name='aes'/></cpu></host>
      <guest><arch name='x86_64'><domain type='kvm'/></arch></guest>
    </capabilities>
    """;
  @TempDir Path dir;
  private final SandboxCli cli = mock(SandboxCli.class);
  private final SandboxCli.Shape shape = new SandboxCli.Shape();
  private Path fleet;
  private Connect first, second;
  private String output;
  private boolean failReadiness;

  @BeforeEach
  void prepare() throws Exception {
    SandboxCliTest.profile(dir);
    var yaml = Files.readString(dir.resolve("lab.yml"));
    Files.writeString(
        dir.resolve("other.yml"), yaml.replace("hv.example.com", "other.example.com"));
    fleet =
        Files.writeString(dir.resolve("fleet.yml"), "profiles: {beta: other.yml, alpha: lab.yml}");
    shape.os = "debian-13";
    shape.cpu = 2;
    first = host(4, 12, 80);
    second = host(8, 8, 70);
  }

  private Connect host(int cpus, int ram, int disk) throws Exception {
    var conn = mock(Connect.class);
    var node = new NodeInfo();
    node.cpus = cpus;
    when(conn.nodeInfo()).thenReturn(node);
    when(conn.getCapabilities()).thenReturn(CAPS);
    var pool = mock(StoragePool.class);
    var info = mock(StoragePoolInfo.class);
    info.available = (long) disk << 30;
    when(conn.storagePoolLookupByName(anyString())).thenReturn(pool);
    when(pool.getInfo()).thenReturn(info);
    when(conn.getFreeMemory()).thenReturn((long) ram << 30);
    when(conn.listAllDomains(0)).thenReturn(new Domain[0]);
    return conn;
  }

  private int run(boolean dry) throws Exception {
    var stdout = System.out;
    var bytes = new ByteArrayOutputStream();
    try (var hypervisor = mockStatic(Hypervisor.class);
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      hypervisor
          .when(
              () -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
          .thenAnswer(i -> "hv.example.com".equals(i.getArgument(2)) ? first : second);
      doAnswer(
              i -> {
                var service =
                    spy(new SandboxService(i.getArgument(0), dir, Duration.ofSeconds(10)));
                if (failReadiness)
                  doThrow(new IOException("cloud-init failed")).when(service).ready(any());
                else doNothing().when(service).ready(any());
                return service;
              })
          .when(cli)
          .service(any());
      System.setOut(out);
      return new SandboxPlacement(cli, shape, List.of("aes", "avx2"), "builder").run(fleet, dry);
    } finally {
      System.setOut(stdout);
      output = bytes.toString(StandardCharsets.UTF_8);
    }
  }

  @Test
  void previewRanksAvailableResourcesWithoutProvisioning() throws Exception {
    try (var p = mockConstruction(Provisioner.class)) {
      assertEquals(0, run(true));
      var result = new ObjectMapper().readTree(output);
      assertEquals("beta", result.path("profile").asText());
      assertEquals("planned", result.path("status").asText());
      assertEquals(8, result.at("/capacityAtSelection/cpus").asInt());
      assertEquals("builder", result.path("name").asText());
      assertFalse(output.contains("example.com"));
      assertFalse(output.contains("/keys/"));
      assertEquals(2, p.constructed().size());
      for (var provisioner : p.constructed()) {
        verify(provisioner).preflight(anyString(), anyString(), anyString(), anyInt());
        verify(provisioner, never()).create(any(), any(), any(), any());
      }
    }
  }

  @Test
  void matchingResourceSnapshotsPreferAlphabeticalAlias() throws Exception {
    second = host(4, 12, 80);
    try (var p = mockConstruction(Provisioner.class)) {
      assertEquals(0, run(true));
      assertEquals("alpha", new ObjectMapper().readTree(output).path("profile").asText());
    }
  }

  @Test
  void missingImageExcludesProfileBeforeProbe() throws Exception {
    var profile = dir.resolve("other.yml");
    Files.writeString(profile, Files.readString(profile).replace("debian-13", "other"));
    try (var p = mockConstruction(Provisioner.class)) {
      assertEquals(0, run(true));
      assertEquals("alpha", new ObjectMapper().readTree(output).path("profile").asText());
      verify(second, never()).nodeInfo();
    }
  }

  @Test
  void liveVcpuAllocationsReduceCapacityOfBusyHosts() throws Exception {
    var busy = mock(Domain.class);
    when(busy.isActive()).thenReturn(1);
    var info = new DomainInfo();
    info.nrVirtCpu = 7;
    when(busy.getInfo()).thenReturn(info);
    when(second.listAllDomains(0)).thenReturn(new Domain[] {busy});
    try (var p = mockConstruction(Provisioner.class)) {
      assertEquals(0, run(true));
      assertEquals("alpha", new ObjectMapper().readTree(output).path("profile").asText());
      verify(busy).free();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"feature", "kvm", "ram", "disk", "offline"})
  void ineligibleHostIsSkippedAndOnlySelectedHostCreates(String problem) throws Exception {
    switch (problem) {
      case "feature" -> when(second.getCapabilities()).thenReturn(CAPS.replace("avx2", "avx"));
      case "kvm" -> when(second.getCapabilities()).thenReturn(CAPS.replace("kvm", "qemu"));
      case "ram" -> when(second.getFreeMemory()).thenReturn(1L << 30);
      case "disk" -> second.storagePoolLookupByName("lab-images").getInfo().available = 9L << 30;
      case "offline" -> when(second.nodeInfo()).thenThrow(mock(LibvirtException.class));
    }
    try (var p = mockConstruction(Provisioner.class)) {
      assertEquals(0, run(false));
      var result = new ObjectMapper().readTree(output);
      assertEquals("alpha", result.path("profile").asText());
      assertEquals("ready", result.path("status").asText());
      assertEquals(2, p.constructed().size());
      verify(p.constructed().get(1)).create(any(), any(), any(), any());
      verify(first, times(2)).nodeInfo();
    }
  }

  @Test
  void neverRetriesAfterAmbiguousProvisioningFailure() throws Exception {
    try (var p =
        mockConstruction(
            Provisioner.class,
            (provisioner, context) -> {
              doThrow(new IOException("lost response"))
                  .when(provisioner)
                  .create(any(), any(), any(), any());
            })) {
      assertThrows(IOException.class, () -> run(false));
      assertEquals(3, p.constructed().size());
      verify(first).nodeInfo();
      verify(second, times(2)).nodeInfo();
    }
  }

  @Test
  void placementUsesEachProfilesAvailableMemoryAndRechecksTheWinner() throws Exception {
    when(first.getFreeMemory()).thenReturn(0L);
    when(second.getFreeMemory()).thenReturn(0L);
    try (var memory = mockStatic(HostMemory.class);
        var p = mockConstruction(Provisioner.class)) {
      memory
          .when(
              () ->
                  HostMemory.availableMiB(
                      eq(first), argThat(profile -> profile.host().equals("hv.example.com"))))
          .thenReturn(2048L);
      memory
          .when(
              () ->
                  HostMemory.availableMiB(
                      eq(second), argThat(profile -> profile.host().equals("other.example.com"))))
          .thenReturn(8192L, 8192L, 2047L);
      assertThrows(IllegalStateException.class, () -> run(false));
      assertEquals(2, p.constructed().size());
      verify(second, times(2)).nodeInfo();
      for (var provisioner : p.constructed())
        verify(provisioner, never()).create(any(), any(), any(), any());
    }
  }

  @Test
  void selectedHostIsRecheckedBeforeCreation() throws Exception {
    when(second.getFreeMemory()).thenReturn(8L << 30, 8L << 30, 1L << 30);
    try (var p = mockConstruction(Provisioner.class)) {
      assertThrows(IllegalStateException.class, () -> run(false));
      assertEquals(2, p.constructed().size());
      for (var provisioner : p.constructed())
        verify(provisioner, never()).create(any(), any(), any(), any());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"alpha", "beta"})
  void cancellationDuringAProbeStopsSelectionEvenWithAnEligibleHost(String alias) throws Exception {
    var cancellation = new InterruptedException("cancelled");
    var interrupted = alias.equals("alpha") ? first : second;
    when(interrupted.getCapabilities())
        .thenAnswer(
            i -> {
              throw cancellation;
            });
    try (var provisioners = mockConstruction(Provisioner.class)) {
      assertSame(cancellation, assertThrows(InterruptedException.class, () -> run(false)));
      verify(interrupted).close();
      if (interrupted == first) verify(second, never()).getCapabilities();
      else verify(first).close();
      for (var provisioner : provisioners.constructed())
        verify(provisioner, never()).create(any(), any(), any(), any());
      assertTrue(output.isEmpty());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"aes", "avx2", "kvm"})
  void selectedHostLosingARequiredCapabilityNeverCreatesOrFallsBack(String capability)
      throws Exception {
    when(second.getCapabilities()).thenReturn(CAPS, CAPS.replace(capability, "missing"));
    try (var provisioners = mockConstruction(Provisioner.class)) {
      var error = assertThrows(IllegalStateException.class, () -> run(false));
      assertTrue(error.getMessage().contains(capability.equals("kvm") ? "KVM" : capability));
      verify(first).close();
      verify(second, times(2)).close();
      assertEquals(2, provisioners.constructed().size());
      for (var provisioner : provisioners.constructed())
        verify(provisioner, never()).create(any(), any(), any(), any());
      assertTrue(output.isEmpty());
    }
  }

  @Test
  void higherFreeRamBreaksATieBeforeTheAlias() throws Exception {
    second = host(4, 13, 80);
    try (var provisioners = mockConstruction(Provisioner.class)) {
      assertEquals(0, run(true));
      var preview = new ObjectMapper().readTree(output);
      assertEquals("beta", preview.path("profile").asText());
      assertEquals(12 * 1024, preview.at("/capacityAtSelection/ramMiB").asInt());
      verify(first).close();
      verify(second).close();
    }
  }

  @Test
  void validatesFleetAndConstraintsBeforeOpeningAnyConnection() throws Exception {
    for (String config :
        List.of(
            "profiles: {}",
            "profiles: {a: null}",
            "profiles: {a: false}",
            "profiles: {a: ' '}",
            "profiles: {a: lab.yml}\nextra: true",
            "profiles: {a: lab.yml}\n---\nprofiles: {b: other.yml}",
            "profiles: {a: lab.yml, b: lab.yml}",
            "profiles: {a: lab.yml, a: other.yml}")) {
      Files.writeString(fleet, config);
      assertThrows(IllegalArgumentException.class, () -> run(true));
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> new SandboxPlacement(cli, shape, List.of("x y"), null));
    Files.writeString(fleet, "profiles: {a: lab.yml}");
    shape.os = "other";
    assertThrows(IllegalArgumentException.class, () -> run(true));
    verify(cli, never()).service(any());
  }

  @Test
  void reportsEveryRejectedHostWhenPolicyAndRuntimeFailuresMix() throws Exception {
    var profile = dir.resolve("other.yml");
    Files.writeString(profile, Files.readString(profile).replace("maxCpu: 4", "maxCpu: 1"));
    when(first.getCapabilities()).thenReturn(CAPS.replace("avx2", "avx"));
    var failure = assertThrows(IllegalStateException.class, () -> run(false));
    assertTrue(failure.getMessage().contains("beta=--cpu"));
    assertTrue(failure.getMessage().contains("alpha=Missing CPU feature avx2"));
    verify(second, never()).nodeInfo();
    assertTrue(output.isEmpty());
  }

  @Test
  void readinessFailureRetainsTheGuestWithoutTryingAnotherHost() throws Exception {
    failReadiness = true;
    var stderr = System.err;
    var bytes = new ByteArrayOutputStream();
    try (var p = mockConstruction(Provisioner.class);
        var events = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      System.setErr(events);
      assertThrows(IOException.class, () -> run(false));
      assertEquals(3, p.constructed().size());
      verify(p.constructed().get(2)).create(any(), any(), any(), any());
      assertTrue(output.isEmpty());
    } finally {
      System.setErr(stderr);
    }
    var events = bytes.toString(StandardCharsets.UTF_8).lines().toList();
    assertEquals(3, events.size());
    var mapper = new ObjectMapper();
    assertEquals("beta", mapper.readTree(events.get(0)).path("profile").asText());
    var created = mapper.readTree(events.get(1));
    var retained = mapper.readTree(events.get(2));
    assertEquals("retained", retained.path("event").asText());
    assertEquals(created.path("id"), retained.path("id"));
    assertEquals(created.path("session"), retained.path("session"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"inactive network", "inactive pool", "wrong format", "too large"})
  void realPreflightSkipsUnusableNetworksPoolsAndImages(String problem) throws Exception {
    preflight(first, "");
    preflight(second, problem);
    assertEquals(0, run(true));
    assertEquals("alpha", new ObjectMapper().readTree(output).path("profile").asText());
    for (var host : List.of(first, second)) {
      verify(host.networkLookupByName("lab-net")).free();
      verify(host.storagePoolLookupByName("lab-images"), never()).refresh(anyInt());
    }
  }

  private static void preflight(Connect conn, String problem) throws Exception {
    var network = mock(Network.class);
    when(conn.networkLookupByName("lab-net")).thenReturn(network);
    when(network.isActive()).thenReturn(problem.equals("inactive network") ? 0 : 1);
    var storage = conn.storagePoolLookupByName("lab-images");
    when(storage.isActive()).thenReturn(problem.equals("inactive pool") ? 0 : 1);
    when(storage.getXMLDesc(0)).thenReturn("<pool type='dir'/>");
    when(storage.listVolumes()).thenReturn(new String[0]);
    var base = mock(StorageVol.class);
    when(storage.storageVolLookupByName(anyString())).thenReturn(base);
    var format = problem.equals("wrong format") ? "raw" : "qcow2";
    when(base.getXMLDesc(0))
        .thenReturn("<volume><target><format type='" + format + "'/></target></volume>");
    when(base.getPath()).thenReturn("/images/debian.qcow2");
    var info = mock(StorageVolInfo.class);
    info.capacity = (10L << 30) + (problem.equals("too large") ? 1 : 0);
    when(base.getInfo()).thenReturn(info);
  }
}
