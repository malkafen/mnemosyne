package com.mnemosyne.app.sandbox;

import com.mnemosyne.app.utils.XmlUtil;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import javax.xml.xpath.XPathFactory;
import org.libvirt.Connect;

final class SandboxDoctor {
  record Check(String status, String message) {}

  private final Map<String, Check> checks = new LinkedHashMap<>();
  private final String searchPath;

  SandboxDoctor(String searchPath) {
    this.searchPath = searchPath;
  }

  int run(SandboxCli cli, String id, String dnsName) throws Exception {
    validateGuest(id, dnsName);
    var profile = SandboxProfile.load(cli.file);
    ok("profile", "Valid sandbox profile");
    if (profile.macos() != null) {
      if (runner(profile)) mac(cli, profile, id, dnsName);
      else skip("host.qemu", "Check runner SSH access first");
    } else if (runner(profile)) {
      connect(cli, profile, id, dnsName);
    } else {
      skip("host.libvirt", "Fix runner.ssh and runner.key first");
    }
    if (profile.macos() == null && !passed("host.libvirt")) {
      for (var name :
          List.of(
              "host.kvm",
              "host.q35",
              "host.cpu",
              "host.ram",
              "host.pool",
              "host.network",
              "host.slots")) skip(name, "Host unavailable");
      for (var alias : profile.images().keySet()) skip("image." + alias, "Host unavailable");
    }
    skipGuest(id);
    boolean healthy = checks.values().stream().noneMatch(c -> c.status().equals("failed"));
    SandboxCli.print(Map.of("ok", healthy, "checks", checks));
    return healthy ? 0 : 1;
  }

  private static void validateGuest(String id, String dnsName) {
    if (id != null) Lease.uuid(id);
    if (dnsName != null) {
      String name = dnsName.endsWith(".") ? dnsName.substring(0, dnsName.length() - 1) : dnsName;
      if (id == null || !SandboxProfile.hostname(name) || name.matches("[0-9.]+"))
        throw new IllegalArgumentException("--dns-name requires a sandbox ID and a hostname");
    }
  }

  private void mac(SandboxCli cli, SandboxProfile profile, String id, String dnsName)
      throws Exception {
    try (var service = cli.service(profile)) {
      try {
        ok("host.qemu", ((MacHost) service.store).doctor());
      } catch (java.io.IOException e) {
        fail("host.qemu", e.getMessage());
      }
      if (id != null) guest(service, id, dnsName);
    }
  }

  private void skipGuest(String id) {
    var reason = id == null ? "Pass ID to check a guest" : "Check host and guest access first";
    for (var name :
        List.of("lease", "ssh", "probe", "cloudInit", "dns", "resolve", "cpu", "nested"))
      checks.putIfAbsent("guest." + name, new Check("skipped", reason));
  }

  private boolean runner(SandboxProfile profile) throws Exception {
    var tools =
        profile.macos() == null ? List.of("ssh", "scp", "genisoimage") : List.of("ssh", "scp");
    for (var tool : tools) {
      boolean installed =
          Arrays.stream(searchPath.split(File.pathSeparator))
              .map(dir -> Path.of(dir, tool))
              .anyMatch(p -> Files.isRegularFile(p) && Files.isExecutable(p));
      check("runner." + tool, installed, "Executable found", "Install " + tool + " on PATH");
    }
    if (profile.host() != null) key("key", profile.key());
    key("guestKey", profile.guestKey());
    probe(
        "runner.guestKey.pub",
        "Provide a valid OpenSSH public key next to guestKey",
        () -> {
          var key = Path.of(profile.guestKey() + ".pub");
          if (!Files.isRegularFile(key) || Files.size(key) > 65536) return null;
          Seed.validatePublicKey(Files.readString(key));
          return "OpenSSH public key present";
        });
    return passed("runner.ssh") && (profile.host() == null || passed("runner.key"));
  }

  private void key(String field, String value) throws Exception {
    var path = Path.of(value);
    probe(
        "runner." + field,
        "Set " + field + " to a readable, nonempty file",
        () ->
            Files.isRegularFile(path) && Files.isReadable(path) && Files.size(path) > 0
                ? "Readable file"
                : null);
  }

  private boolean passed(String name) {
    return checks.get(name).status().equals("ok");
  }

  private void connect(SandboxCli cli, SandboxProfile profile, String id, String dnsName)
      throws Exception {
    SandboxService service;
    try {
      service = cli.service(profile);
    } catch (InterruptedException e) {
      throw e;
    } catch (LinkageError error) {
      fail("host.libvirt", "Install the libvirt client library on the runner");
      return;
    } catch (Exception e) {
      fail("host.libvirt", "Check host, port, known_hosts, SSH credentials and libvirt access");
      return;
    }
    try (service) {
      ok("host.libvirt", "Connected over SSH with host key checking");
      host(profile, service.libvirt());
      if (id != null) guest(service, id, dnsName);
    }
  }

  private void host(SandboxProfile profile, SandboxStore store) throws Exception {
    var conn = store.connection();
    probe("host.kvm", "Enable x86_64 KVM support on the host", () -> capabilities(conn));
    checks.putIfAbsent("host.q35", new Check("skipped", "Check host KVM support first"));
    checks.putIfAbsent("host.cpu", new Check("skipped", "Check host capabilities first"));
    probe(
        "host.ram",
        "Check available memory for defaults.ram plus 1 GiB",
        () -> {
          long mib = HostMemory.availableMiB(conn, profile);
          return mib >= profile.defaults().ram() + HostMemory.RESERVE_MIB
              ? mib + " MiB available"
              : null;
        });
    probe(
        "host.pool",
        "Use an active directory pool with defaults.disk plus 1 GiB free",
        () -> pool(profile, conn));
    probe(
        "host.network",
        "Set network to an active libvirt network",
        () -> {
          var net = conn.networkLookupByName(profile.network());
          try {
            return net.isActive() == 1 ? "Active" : null;
          } finally {
            net.free();
          }
        });
    probe(
        "host.slots",
        "Check leases, limits.maxVMs and ipRange",
        () -> {
          SandboxProvisioning.allocate(profile, store.all(), 1);
          return "Slot and address available";
        });
    images(profile, conn);
  }

  private String pool(SandboxProfile profile, Connect conn) throws Exception {
    var pool = conn.storagePoolLookupByName(profile.pool());
    try {
      long gib = pool.getInfo().available >> 30;
      if (pool.isActive() != 1 || gib < profile.defaults().disk() + 1L) return null;
      var type = XmlUtil.parse(pool.getXMLDesc(0)).getDocumentElement().getAttribute("type");
      return "dir".equals(type) ? gib + " GiB free" : null;
    } finally {
      pool.free();
    }
  }

  private void images(SandboxProfile profile, Connect conn) throws Exception {
    var provisioner = new Provisioner(conn, profile.pool(), profile.network(), profile.cpuMode());
    var uuid = UUID.randomUUID().toString();
    for (var image : new TreeMap<>(profile.images()).entrySet()) {
      var name = "image." + image.getKey();
      if (!passed("host.pool") || !passed("host.network")) {
        skip(name, "Check host.pool and host.network first");
        continue;
      }
      probe(
          name,
          "Check base qcow2, defaults.disk and dedicated network",
          () -> {
            provisioner.preflight(
                "sb-" + uuid.replace("-", ""), uuid, image.getValue(), profile.defaults().disk());
            return "Provisioning preflight passed";
          });
    }
  }

  private String capabilities(Connect conn) throws Exception {
    var doc = XmlUtil.parse(conn.getCapabilities());
    var xpath = XPathFactory.newInstance().newXPath();
    var names = HostCpu.features(conn, doc);
    if (names.isEmpty()) skip("host.cpu", "No CPU flags reported by libvirt");
    else ok("host.cpu", String.join(" ", names));
    String kvm = "/capabilities/guest/arch[@name='x86_64']/domain[@type='kvm']";
    if (!xpath.evaluateExpression(kvm, doc, Boolean.class)) return null;
    // Explicit machines on the KVM domain override the architecture-wide list.
    String machines = "(" + kvm + "/machine | " + kvm + "[not(machine)]/../machine)";
    if (!xpath.evaluateExpression(machines, doc, Boolean.class))
      skip("host.q35", "No machine types reported by libvirt");
    else
      check(
          "host.q35",
          xpath.evaluateExpression(
              machines + "[normalize-space(.)='q35' or @canonical='q35']", doc, Boolean.class),
          "q35 machine available",
          "Use a KVM host with the q35 machine required by sandbox guests");
    return "x86_64 KVM advertised";
  }

  private void guest(SandboxService service, String id, String dnsName) throws Exception {
    Lease lease;
    try {
      lease = service.store.runningGuest(id);
      ok("guest.lease", "Running and owned by this profile");
    } catch (InterruptedException e) {
      throw e;
    } catch (Exception e) {
      fail("guest.lease", "Check ID, ownership, network and expiry with sandbox inspect");
      return;
    }
    if (!passed("runner.guestKey")) return;
    probe(
        "guest.ssh",
        "Check the SSH pin, guest access and identity with sandbox wait ID",
        () -> {
          var command = service.guest(lease).pinnedCommand(GuestDiagnostics.command(dnsName));
          var result = SessionExec.capture(lease, command, service.remaining(lease), 16384);
          if (result.exitCode() != 0) return null;
          probe(
              "guest.probe",
              "Unexpected guest output. Check shell startup scripts and guest tools",
              () -> {
                if (result.stdoutTruncated()) return null;
                checks.putAll(GuestDiagnostics.parse(result.stdout(), dnsName != null));
                return "Received guest diagnostics";
              });
          return "SSH pin and guest ID verified";
        });
  }

  private void probe(String name, String hint, SandboxService.Work<String> work) throws Exception {
    try {
      var message = work.perform();
      check(name, message != null, message, hint);
    } catch (InterruptedException e) {
      throw e;
    } catch (Exception e) {
      fail(name, hint);
    }
  }

  private void check(String name, boolean pass, String detail, String hint) {
    if (pass) ok(name, detail);
    else fail(name, hint);
  }

  private void ok(String name, String detail) {
    checks.put(name, new Check("ok", detail));
  }

  private void fail(String name, String hint) {
    checks.put(name, new Check("failed", hint));
  }

  private void skip(String name, String hint) {
    checks.put(name, new Check("skipped", hint));
  }
}
