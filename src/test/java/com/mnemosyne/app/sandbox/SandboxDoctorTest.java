package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.*;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.*;
import org.mockito.MockedStatic;

class SandboxDoctorTest {
  private static final String ID = SandboxCliTest.L.id();
  private static final String HOST =
      """
      <capabilities><host><cpu><feature name='vmx'/><feature name='avx2'/></cpu></host>
      <guest><arch name='x86_64'><domain type='kvm'/></arch></guest></capabilities>
      """;
  @TempDir Path dir;
  SandboxCli cli = new SandboxCli();

  @BeforeEach
  void profile() throws Exception {
    for (var tool : List.of("ssh", "scp", "genisoimage"))
      Files.createSymbolicLink(dir.resolve(tool), Path.of("/bin/sh"));
    var key = Files.writeString(dir.resolve("identity"), "fixture");
    Files.writeString(dir.resolve("identity.pub"), "ssh-ed25519 AQID");
    cli.file =
        Files.writeString(
            dir.resolve("lab.yml"),
            Files.readString(Path.of(SandboxCliTest.FILE))
                .replace("/keys/guest", key.toString())
                .replace("/keys/hypervisor", key.toString()));
  }

  private JsonNode run(int expected, String id, String name) throws Exception {
    var original = System.out;
    var bytes = new ByteArrayOutputStream();
    try (var out = new PrintStream(bytes)) {
      System.setOut(out);
      assertThat(new SandboxDoctor(dir.toString()).run(cli, id, name)).isEqualTo(expected);
    } finally {
      System.setOut(original);
    }
    assertThat(bytes.toString())
        .doesNotContain(dir.toString(), "fixture", "AQID", "hv.example.com");
    var report = new ObjectMapper().readTree(bytes.toByteArray());
    assertThat(report.get("ok").asBoolean()).isEqualTo(expected == 0);
    return report.get("checks");
  }

  private Connect readyHost(MockedStatic<Hypervisor> hypervisor) throws Exception {
    var conn = SandboxCliTest.connect(hypervisor);
    when(conn.getCapabilities()).thenReturn(HOST);
    var network = mock(Network.class);
    when(conn.networkLookupByName("lab-net")).thenReturn(network);
    when(network.isActive()).thenReturn(1);
    var pool = conn.storagePoolLookupByName("lab-images");
    when(pool.isActive()).thenReturn(1);
    when(pool.getXMLDesc(0)).thenReturn("<pool type='dir'/>");
    when(pool.listVolumes()).thenReturn(new String[0]);
    var base = mock(StorageVol.class);
    when(pool.storageVolLookupByName("debian-13-genericcloud-amd64.qcow2")).thenReturn(base);
    when(base.getXMLDesc(0)).thenReturn("<volume><target><format type='qcow2'/></target></volume>");
    when(base.getPath()).thenReturn("/images/base.qcow2");
    when(base.getInfo()).thenReturn(mock(StorageVolInfo.class));
    return conn;
  }

  @Test
  void validatesArgumentsBeforeConnecting() {
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      for (var args :
          List.of(
              "invalid",
              "--dns-name example.com",
              ID + " --dns-name a/b",
              ID + " --dns-name service.example.com..",
              ID + " --dns-name 192.0.2.1.",
              ID + " --dns-name .",
              ID + " --dns-name=-invalid",
              ID + " --dns-name " + "a".repeat(64) + ".example.com",
              ID + " --dns-name 192.0.2.1",
              "--timeout 8d"))
        assertThat(SandboxCli.execute(("doctor -f " + cli.file + " " + args).split(" ")))
            .isEqualTo(2);
      hypervisor.verifyNoInteractions();
    }
  }

  @Test
  void runnerReportsMissingKeysAndToolsWithoutConnecting() throws Exception {
    Files.writeString(dir.resolve("identity"), "");
    Files.writeString(dir.resolve("identity.pub"), "bad");
    Files.delete(dir.resolve("scp"));
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      var report = run(1, ID, null);
      for (var name : List.of("runner.key", "runner.guestKey.pub", "runner.scp"))
        assertThat(report.path(name).path("status").asText()).isEqualTo("failed");
      assertThat(report.at("/host.libvirt/status").asText()).isEqualTo("skipped");
      assertThat(report.at("/guest.ssh/status").asText()).isEqualTo("skipped");
      hypervisor.verifyNoInteractions();
    }
  }

  @Test
  void connectionFailureHasActionableErrorAndSkipsDownstreamChecks() throws Exception {
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      hypervisor
          .when(
              () -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
          .thenThrow(new java.io.IOException("fixture"));
      var report = run(1, null, null);
      assertThat(report.at("/host.libvirt/message").asText()).contains("known_hosts");
      for (var name : List.of("host.kvm", "image.debian-13", "guest.ssh"))
        assertThat(report.path(name).path("status").asText()).isEqualTo("skipped");
    }
  }

  @Test
  void checksHostWithoutCreatingResourcesOrPinningGuests() throws Exception {
    try (var hypervisor = mockStatic(Hypervisor.class);
        var guests = mockConstruction(Guest.class)) {
      var conn = readyHost(hypervisor);
      var report = run(0, null, null);
      assertThat(report.at("/host.cpu/message").asText()).isEqualTo("avx2 vmx");
      assertThat(report.at("/image.debian-13/status").asText()).isEqualTo("ok");
      assertThat(report.at("/guest.nested/status").asText()).isEqualTo("skipped");
      assertThat(guests.constructed()).isEmpty();
      verify(conn, never()).domainCreateXML(anyString(), anyInt());
      var pool = conn.storagePoolLookupByName("lab-images");
      verify(pool, never()).refresh(anyInt());
      verify(pool, never()).storageVolCreateXML(anyString(), anyInt());
      verify(conn).close();
    }
  }

  @Test
  void reportsIndependentHostFailuresAndSkipsUnavailableDetails() throws Exception {
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      var conn = readyHost(hypervisor);
      when(conn.getFreeMemory()).thenReturn(1024L << 20);
      when(conn.getCapabilities()).thenReturn("<capabilities/>");
      when(conn.networkLookupByName("lab-net").isActive()).thenReturn(0);
      var report = run(1, ID, null);
      for (var name : List.of("host.kvm", "host.ram", "host.network", "guest.lease"))
        assertThat(report.path(name).path("status").asText()).isEqualTo("failed");
      for (var name : List.of("host.cpu", "image.debian-13", "guest.ssh"))
        assertThat(report.path(name).path("status").asText()).isEqualTo("skipped");
    }
  }

  private Domain runningGuest(Connect conn) throws Exception {
    var lease =
        new Lease(
            ID,
            "ci-lab",
            "job",
            "lab-images",
            "lab-net",
            "debian-13",
            "192.0.2.10/24",
            1,
            1024,
            10,
            1,
            Instant.now().getEpochSecond() + 300,
            null);
    String xml =
        """
        <domain><name>%s</name><uuid>%s</uuid>%s
        <devices><interface><source network='lab-net'/></interface></devices></domain>
        """
            .formatted(ID, lease.uuid(), lease.metadata());
    var domain = mock(Domain.class);
    when(conn.domainLookupByUUIDString(lease.uuid())).thenReturn(domain);
    when(domain.isActive()).thenReturn(1);
    when(domain.isPersistent()).thenReturn(1);
    when(domain.getXMLDesc(anyInt())).thenReturn(xml);
    return domain;
  }

  @Test
  void usesPinnedCommandOnlyAfterCheckingTheGuestLease() throws Exception {
    var command = GuestDiagnostics.command("service.example.com.");
    try (var hypervisor = mockStatic(Hypervisor.class);
        var guests =
            mockConstruction(
                Guest.class,
                (g, c) ->
                    when(g.pinnedCommand(command))
                        .thenReturn(
                            List.of("printf", "ready\ndns\nresolved\nkvm\ncpu avx2 svm\n")))) {
      var conn = readyHost(hypervisor);
      var d = runningGuest(conn);
      var report = run(0, ID, "service.example.com.");
      verify(guests.constructed().get(0)).pinnedCommand(command);
      assertThat(report.at("/guest.resolve/status").asText()).isEqualTo("ok");
      assertThat(report.at("/guest.nested/status").asText()).isEqualTo("ok");
      when(d.isActive()).thenReturn(0);
      assertThat(run(1, ID, null).at("/guest.lease/status").asText()).isEqualTo("failed");
      assertThat(guests.constructed()).hasSize(1);
    }
  }

  @Test
  void detectsMissingQ35AndRespectsKvmSpecificMachineTypes() throws Exception {
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      var conn = readyHost(hypervisor);
      assertThat(run(0, null, null).at("/host.q35/status").asText()).isEqualTo("skipped");
      var xml =
          HOST.replace(
              "<domain type='kvm'/>",
              "<machine canonical='pc-q35-9.1'>q35</machine><domain type='kvm'/>");
      when(conn.getCapabilities()).thenReturn(xml);
      assertThat(run(0, null, null).at("/host.q35/status").asText()).isEqualTo("ok");
      when(conn.getCapabilities())
          .thenReturn(
              xml.replace(
                  "<domain type='kvm'/>", "<domain type='kvm'><machine>pc</machine></domain>"));
      var report = run(1, null, null);
      assertThat(report.at("/host.q35/status").asText()).isEqualTo("failed");
      assertThat(report.at("/host.kvm/status").asText()).isEqualTo("ok");
      when(conn.getCapabilities()).thenReturn(xml.replace("x86_64", "aarch64"));
      assertThat(run(1, null, null).at("/host.q35/status").asText()).isEqualTo("skipped");
    }
  }

  @Test
  void reportsAvailableMemoryAndKeepsTheReserve() throws Exception {
    try (var hypervisor = mockStatic(Hypervisor.class);
        var memory = mockStatic(HostMemory.class)) {
      var conn = readyHost(hypervisor);
      memory.when(() -> HostMemory.availableMiB(eq(conn), any())).thenReturn(2048L, 2047L);
      assertThat(run(0, null, null).at("/host.ram/message").asText())
          .isEqualTo("2048 MiB available");
      assertThat(run(1, null, null).at("/host.ram/status").asText()).isEqualTo("failed");
      verify(conn, never()).getFreeMemory();
    }
  }

  @Test
  void defaultReserveFitsExactlyAndOneByteLessFails() throws Exception {
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      var conn = readyHost(hypervisor);
      var pool = conn.storagePoolLookupByName("lab-images");
      pool.getInfo().available = 11L << 30;
      when(conn.getFreeMemory()).thenReturn(2L << 30);
      assertThat(run(0, null, null).at("/host.pool/status").asText()).isEqualTo("ok");
      pool.getInfo().available--;
      when(conn.getFreeMemory()).thenReturn((2L << 30) - 1);
      var report = run(1, null, null);
      assertThat(report.at("/host.pool/status").asText()).isEqualTo("failed");
      assertThat(report.at("/host.ram/status").asText()).isEqualTo("failed");
      assertThat(report.at("/image.debian-13/status").asText()).isEqualTo("skipped");
    }
  }

  @Test
  void reportsEachImageAndReleasesNetworkAndPoolHandlesOnFailure() throws Exception {
    Files.writeString(
        cli.file,
        Files.readString(cli.file).replace("images:", "images:\n  invalid: invalid.qcow2"));
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      var conn = readyHost(hypervisor);
      var pool = conn.storagePoolLookupByName("lab-images");
      when(pool.storageVolLookupByName("invalid.qcow2"))
          .thenThrow(new IllegalStateException("fixture"));
      var report = run(1, null, null);
      assertThat(report.at("/image.invalid/status").asText()).isEqualTo("failed");
      assertThat(report.at("/image.debian-13/status").asText()).isEqualTo("ok");
      verify(pool, times(3)).free();
      verify(conn.networkLookupByName("lab-net"), times(3)).free();
    }
  }

  @Test
  void reportsMissingNativeLibraryWithoutRawErrors() throws Exception {
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      hypervisor
          .when(
              () -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
          .thenThrow(new UnsatisfiedLinkError("fixture"));
      var report = run(1, ID, null);
      assertThat(report.at("/host.libvirt/message").asText()).contains("libvirt client library");
      assertThat(report.at("/guest.probe/status").asText()).isEqualTo("skipped");
    }
  }

  @Test
  void distinguishesMalformedAndTruncatedOutputFromSshErrors() throws Exception {
    for (String command : List.of("echo fixture", "printf '%20000s' x")) {
      try (var hypervisor = mockStatic(Hypervisor.class);
          var guests =
              mockConstruction(
                  Guest.class,
                  (g, c) ->
                      when(g.pinnedCommand(anyList())).thenReturn(List.of("sh", "-c", command)))) {
        runningGuest(readyHost(hypervisor));
        var report = run(1, ID, null);
        assertThat(report.at("/guest.ssh/status").asText()).isEqualTo("ok");
        assertThat(report.at("/guest.probe/status").asText()).isEqualTo("failed");
        assertThat(report.at("/guest.cloudInit/status").asText()).isEqualTo("skipped");
      }
    }
  }

  @Test
  void probesCannotAcceptANewPinOrReportGuestReadinessOnTimeout() throws Exception {
    cli.timeout = "1s";
    for (String command : List.of("exit 125", "exit 255", "exec sleep 30")) {
      try (var hypervisor = mockStatic(Hypervisor.class);
          var guests =
              mockConstruction(
                  Guest.class,
                  (g, c) ->
                      when(g.pinnedCommand(anyList())).thenReturn(List.of("sh", "-c", command)))) {
        runningGuest(readyHost(hypervisor));
        var report = run(1, ID, null);
        assertThat(report.at("/guest.ssh/status").asText()).isEqualTo("failed");
        assertThat(report.at("/guest.probe/status").asText()).isEqualTo("skipped");
        verify(guests.constructed().get(0), never()).awaitReady(any());
      }
    }
  }

  @Test
  void cliReportsMissingRunnerCredentialsWithoutContactingTheHost() throws Exception {
    Files.delete(dir.resolve("identity"));
    var original = System.out;
    var bytes = new ByteArrayOutputStream();
    try (var out = new PrintStream(bytes);
        var hypervisor = mockStatic(Hypervisor.class)) {
      System.setOut(out);
      assertThat(
              SandboxCli.execute(
                  "doctor", "-f", cli.file.toString(), ID, "--dns-name", "service.example.com."))
          .isEqualTo(1);
      hypervisor.verifyNoInteractions();
    } finally {
      System.setOut(original);
    }
    var result = new ObjectMapper().readTree(bytes.toByteArray());
    assertThat(result.path("ok").booleanValue()).isFalse();
    assertThat(result.at("/checks/runner.key/status").asText()).isEqualTo("failed");
    assertThat(result.at("/checks/host.libvirt/status").asText()).isEqualTo("skipped");
    assertThat(result.at("/checks/guest.resolve/status").asText()).isEqualTo("skipped");
    assertThat(bytes.toString()).doesNotContain(dir.toString(), "hv.example.com");
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 65536, 65537})
  void onlyReadsPublicKeysWithinTheSizeLimit(int size) throws Exception {
    var pub = dir.resolve("identity.pub");
    var prefix = "ssh-ed25519 AQID ";
    if (size == 0) Files.delete(pub);
    else Files.writeString(pub, prefix + "x".repeat(size - prefix.length()));
    try (var hypervisor = mockStatic(Hypervisor.class)) {
      var conn = readyHost(hypervisor);
      boolean valid = size == 65536;
      var report = run(valid ? 0 : 1, null, null);
      assertThat(report.at("/runner.guestKey.pub/status").asText())
          .isEqualTo(valid ? "ok" : "failed");
      assertThat(report.at("/host.libvirt/status").asText()).isEqualTo("ok");
      verify(conn).close();
    }
  }

  @Test
  void cancellationDuringConnectPropagatesToTheCaller() throws Exception {
    cli = spy(cli);
    var cancellation = new InterruptedException("cancelled");
    doThrow(cancellation).when(cli).service(any());
    assertThatThrownBy(() -> run(1, ID, null)).isSameAs(cancellation);
  }

  @ParameterizedTest
  @ValueSource(strings = {"host", "lease", "guest"})
  void cancellationStopsDiagnosticsAndReleasesTheConnection(String phase) throws Exception {
    var cancellation = new InterruptedException("cancelled");
    try (var hypervisor = mockStatic(Hypervisor.class);
        var guests =
            mockConstruction(
                Guest.class,
                (g, context) ->
                    when(g.pinnedCommand(anyList()))
                        .thenAnswer(
                            i -> {
                              throw cancellation;
                            }))) {
      var conn = readyHost(hypervisor);
      var domain = runningGuest(conn);
      if (phase.equals("host"))
        when(conn.getCapabilities())
            .thenAnswer(
                i -> {
                  throw cancellation;
                });
      if (phase.equals("lease"))
        when(domain.isActive())
            .thenAnswer(
                i -> {
                  throw cancellation;
                });

      assertThatThrownBy(() -> run(1, ID, null)).isSameAs(cancellation);
      verify(conn).close();
      if (phase.equals("host")) verify(conn, never()).getFreeMemory();
      else verify(domain).free();
      assertThat(guests.constructed()).hasSize(phase.equals("guest") ? 1 : 0);
    }
  }
}
