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

  @Test
  void usesPinnedCommandOnlyAfterCheckingTheGuestLease() throws Exception {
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
    var command = GuestDiagnostics.command("service.example.com");
    try (var hypervisor = mockStatic(Hypervisor.class);
        var guests =
            mockConstruction(
                Guest.class,
                (g, c) ->
                    when(g.pinnedCommand(command))
                        .thenReturn(
                            List.of("printf", "ready\ndns\nresolved\nkvm\ncpu avx2 svm\n")))) {
      var conn = readyHost(hypervisor);
      var d = mock(Domain.class);
      when(conn.domainLookupByUUIDString(lease.uuid())).thenReturn(d);
      when(d.isActive()).thenReturn(1);
      when(d.isPersistent()).thenReturn(1);
      when(d.getXMLDesc(anyInt())).thenReturn(xml);
      var report = run(0, ID, "service.example.com");
      verify(guests.constructed().get(0)).pinnedCommand(command);
      assertThat(report.at("/guest.resolve/status").asText()).isEqualTo("ok");
      assertThat(report.at("/guest.nested/status").asText()).isEqualTo("ok");
      when(d.isActive()).thenReturn(0);
      assertThat(run(1, ID, null).at("/guest.lease/status").asText()).isEqualTo("failed");
      assertThat(guests.constructed()).hasSize(1);
    }
  }

  @Test
  void runsShellProbeWithLocalStandInsAndOnlyResolvesAnExplicitName() throws Exception {
    var cloud = Files.writeString(dir.resolve("cloud-init"), "#!/bin/sh\necho 'status: done'\n");
    assertThat(cloud.toFile().setExecutable(true)).isTrue();
    var getent =
        Files.writeString(
            dir.resolve("getent"),
            """
        #!/bin/sh
        echo "$@" > lookup
        """);
    assertThat(getent.toFile().setExecutable(true)).isTrue();
    for (var name : List.of("", "service.example.com")) {
      var args = GuestDiagnostics.command(name.isEmpty() ? null : name);
      var script = "grep() { return 0; }\nawk() { echo 'vmx avx2'; }\n" + args.get(2);
      var process =
          new ProcessBuilder("/bin/sh", "-c", script, "doctor", args.get(4))
              .directory(dir.toFile());
      process.environment().put("PATH", dir.toString());
      var probe = process.start();
      assertThat(probe.waitFor()).isZero();
      var report =
          GuestDiagnostics.parse(
              new String(probe.getInputStream().readAllBytes()), !name.isEmpty());
      assertThat(report.get("guest.cloudInit").status()).isEqualTo("ok");
      assertThat(report.get("guest.resolve").status()).isEqualTo(name.isEmpty() ? "skipped" : "ok");
      assertThat(report.get("guest.cpu").message()).isEqualTo("avx2 vmx");
      if (name.isEmpty()) assertThat(dir.resolve("lookup")).doesNotExist();
      else assertThat(Files.readString(dir.resolve("lookup"))).isEqualTo("ahostsv4 " + name + "\n");
    }
  }

  @Test
  void distinguishesWarningsFromRequestedFailuresAndRejectsInvalidOutput() {
    var report = GuestDiagnostics.parse("pending\nmissing\nfailed\nunavailable\ncpu vmx\n", true);
    for (var name : List.of("guest.cloudInit", "guest.resolve"))
      assertThat(report.get(name).status()).isEqualTo("failed");
    for (var name : List.of("guest.dns", "guest.nested"))
      assertThat(report.get(name).status()).isEqualTo("warning");
    assertThatThrownBy(() -> GuestDiagnostics.parse("noise\n", false))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
