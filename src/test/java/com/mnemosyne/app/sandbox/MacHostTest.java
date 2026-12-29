package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.*;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MacHostTest {
  private static final Path EXAMPLE = Path.of("configs/sandbox.macos.example.yml");
  private static final String BASE =
      """
      owner: local
      guestKey: /keys/guest
      images: {debian: base.qcow2}
      """;

  @TempDir Path dir;

  private SandboxProfile profile(String fields) throws IOException {
    return SandboxProfile.load(Files.writeString(dir.resolve("profile.yml"), BASE + fields));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "macos: {}",
        "macos: {directory: relative}",
        "macos: {directory: /images/../other}",
        "macos: {directory: /images, qemuPrefix: '/bin;true'}",
        "macos: {directory: /images, architecture: ppc}",
        "macos: {directory: /images, acceleration: kvm}",
        "macos: {directory: /images, extra: true}",
        "macos: {directory: /images}\nnetwork: lab",
        "macos: {directory: /images}\ncpuMode: host-passthrough",
        "macos: {directory: /images}\nuser: deploy",
        "macos: {directory: /images}\nhost: mac.example.com",
        "macos: {directory: /images}\nhost: mac.example.com\nuser: deploy\nkey: /ssh/key%h"
      })
  void rejectsIncompleteOrMixedProfiles(String fields) {
    assertThatThrownBy(() -> profile(fields)).isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void localMacUsesItsOwnSocketAndKeepsTheGuestPin() throws Exception {
    var p = SandboxProfile.load(EXAMPLE);
    assertThat(p.macos().architecture()).isEqualTo("aarch64");
    assertThat(p.macos().acceleration()).isEqualTo("auto");
    assertThat(new MacTransport(p).command()).startsWith("/usr/bin/python3", "-I", "-c");
    try (var libvirt = mockStatic(Hypervisor.class);
        var service = new SandboxService(p, dir, Duration.ofMinutes(1))) {
      var guest = service.guest(SandboxCliTest.L);
      var id = guest.id();
      assertThat(guest.ssh(dir.resolve(id + ".known_hosts")))
          .contains(
              "-oProxyCommand=/usr/bin/nc -U /opt/mnemosyne/" + id + "/ssh.sock",
              "-oHostKeyAlias=" + id,
              "-oStrictHostKeyChecking=yes");
      assertThatThrownBy(service::libvirt).isInstanceOf(IllegalArgumentException.class);
      libvirt.verifyNoInteractions();
    }
  }

  @Test
  void remoteMacUsesTheHostKeyForBothManagementAndGuestAccess() throws Exception {
    var p =
        profile(
            """
        macos: {directory: /images}
        host: mac.example.com
        port: 2222
        user: deploy
        key: /keys/mac
        """);
    var command = new MacTransport(p).command();
    assertThat(command)
        .startsWith("ssh", "-Ta")
        .contains(
            "-oStrictHostKeyChecking=yes",
            "-oBatchMode=yes",
            "-oIdentitiesOnly=yes",
            "/keys/mac",
            "2222",
            "deploy@mac.example.com")
        .doesNotContain("/keys/guest");
    try (var service = new SandboxService(p, dir, Duration.ofMinutes(1))) {
      var guest = service.guest(SandboxCliTest.L);
      assertThat(guest.ssh(dir.resolve("provisional")))
          .anySatisfy(
              opt ->
                  assertThat(opt)
                      .startsWith("-oProxyCommand=ssh ")
                      .contains(
                          "StrictHostKeyChecking=yes",
                          "-i /keys/mac -p 2222 deploy@mac.example.com /usr/bin/nc -U /images/"
                              + guest.id()
                              + "/ssh.sock"));
    }
  }

  @Test
  void missingHostIdentityFailsBeforeSsh() throws Exception {
    var p =
        profile(
            "macos: {directory: /images}\nhost: mac.example.com\nuser: deploy\nkey: "
                + dir.resolve("missing"));
    assertThatThrownBy(() -> new MacHost(p).all())
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("key");
  }

  @Test
  void rejectsASocketFromAnotherGuest() {
    assertThatThrownBy(
            () ->
                new Guest(
                    null,
                    22,
                    null,
                    null,
                    "/keys/guest",
                    "192.0.2.10",
                    "sb-" + "a".repeat(32),
                    dir,
                    "/images/sb-" + "b".repeat(32) + "/ssh.sock"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("socket");
  }

  @Test
  void discoveryFiltersLibvirtCommandsAndKeepsPrivatePathsOutOfJson() throws Exception {
    var bytes = new ByteArrayOutputStream();
    var stdout = System.out;
    try (var ignored = mockConstruction(MacTransport.class)) {
      try (var out = new PrintStream(bytes)) {
        System.setOut(out);
        assertThat(SandboxCli.execute("capabilities", "-f", EXAMPLE.toString())).isZero();
      } finally {
        System.setOut(stdout);
      }
      var catalog = new ObjectMapper().readTree(bytes.toByteArray());
      assertThat(catalog.has("cpuMode")).isFalse();
      assertThat(catalog.at("/macos/architecture").asText()).isEqualTo("aarch64");
      assertThat(bytes.toString()).doesNotContain("/keys/", "/opt/");
      var commands = catalog.get("commands");
      for (String name : List.of("create", "run", "wait", "exec", "destroy", "gc"))
        assertThat(commands.has(name)).isTrue();
      for (String name : MacHost.UNSUPPORTED) assertThat(commands.has(name)).isFalse();
      assertThat(SandboxCli.execute("reset", SandboxCliTest.L.id(), "-f", EXAMPLE.toString()))
          .isEqualTo(2);
      assertThat(ignored.constructed()).isEmpty();
    }
  }

  @Test
  void createsDistinctLeasesInOneSessionWithoutSendingPrivateKeys() throws Exception {
    var key = Files.writeString(dir.resolve("guest"), "fixture");
    Files.writeString(dir.resolve("guest.pub"), "ssh-ed25519 AQID comment");
    var yaml = BASE.replace("/keys/guest", key.toString()) + "macos: {directory: /images}";
    var p = SandboxProfile.load(Files.writeString(dir.resolve("mac.yml"), yaml));
    var request = new SandboxService.Request("debian", p.defaults(), 2, null, List.of("db", "api"));
    try (var transports = mockConstruction(MacTransport.class);
        var service = new SandboxService(p, dir, Duration.ofMinutes(1))) {
      var leases = service.provision(request, true);
      assertThat(leases).extracting(Lease::name).containsExactly("db", "api");
      assertThat(leases).extracting(Lease::session).containsOnly(leases.get(0).session());
      assertThat(leases).extracting(Lease::id).doesNotHaveDuplicates();
      var host = transports.constructed().get(0);
      verify(host)
          .call(
              eq("preview"),
              argThat(
                  data -> {
                    assertThat(SandboxCli.json(data))
                        .contains("ssh-ed25519 AQID", "base.qcow2", leases.get(0).id())
                        .doesNotContain("fixture", "comment", dir.toString());
                    return true;
                  }));
      verifyNoMoreInteractions(host);
    }
  }
}
