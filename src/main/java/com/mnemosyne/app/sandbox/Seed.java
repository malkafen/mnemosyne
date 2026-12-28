package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

record Seed(
    String id,
    String cidr,
    String gateway,
    List<String> dns,
    String publicKey,
    List<String> hosts) {
  Seed(String id, String cidr, String gateway, List<String> dns, String publicKey) {
    this(id, cidr, gateway, dns, publicKey, List.of());
  }

  Seed {
    if (!id.matches("sb-[0-9a-f]{32}")) throw new IllegalArgumentException("Invalid sandbox id");
    if (!cidr.matches("[0-9.]+/[0-9]{1,2}") || (gateway != null && !gateway.matches("[0-9.]+"))) {
      throw new IllegalArgumentException("Invalid sandbox IP or gateway");
    }
    dns = List.copyOf(dns);
    if (dns.stream().anyMatch(address -> !address.matches("[0-9.]+")))
      throw new IllegalArgumentException("Invalid sandbox DNS address");
    hosts = List.copyOf(hosts);
    for (String line : hosts)
      if (!line.matches("[0-9.]+ [A-Za-z0-9-]+"))
        throw new IllegalArgumentException("Invalid lab host");
    publicKey = validatePublicKey(publicKey);
  }

  static String validatePublicKey(String publicKey) {
    String[] fields = publicKey.strip().split("[ \\t]+", 3);
    if (fields.length < 2
        || !fields[0].matches("(ssh-|ecdsa-|sk-)[a-zA-Z0-9@._-]+")
        || !fields[1].matches("[a-zA-Z0-9+/]+={0,2}")) {
      throw new IllegalArgumentException("guestKey requires a valid OpenSSH .pub file");
    }
    return fields[0] + " " + fields[1];
  }

  Seed withHosts(List<String> peers) {
    return new Seed(id, cidr, gateway, dns, publicKey, peers);
  }

  String mac() {
    return "02:" + id.substring(3, 13).replaceAll("(..)(?=.)", "$1:");
  }

  String userData() {
    return """
        #cloud-config
        runcmd:
          - if getent group kvm >/dev/null; then usermod -aG kvm admin; fi
        users:
          - name: admin
            shell: /bin/bash
            lock_passwd: true
            sudo: ALL=(ALL) NOPASSWD:ALL
            ssh_authorized_keys:
              - '%s'
        ssh_pwauth: false
        disable_root: true
        write_files:
          - path: /etc/mnemosyne-id
            content: '%s'
        """
            .formatted(publicKey, id)
        + (hosts.isEmpty()
            ? ""
            : """
              - path: /etc/hosts
                append: true
                content: |
                  %s
            """
                .formatted(String.join("\n      ", hosts)));
  }

  String networkConfig() {
    return """
        version: 2
        ethernets:
          vif0:
            match:
              macaddress: '%s'
            set-name: vif0
            dhcp4: false
            addresses: ['%s']
        """
            .formatted(mac(), cidr)
        + (gateway == null ? "" : "    gateway4: " + gateway + "\n")
        + (dns.isEmpty()
            ? ""
            : "    nameservers:\n      addresses: ['" + String.join("', '", dns) + "']\n");
  }

  byte[] iso() throws IOException, InterruptedException {
    Path dir = Files.createTempDirectory("mnemosyne-seed-");
    Path image = dir.resolve("seed.iso");
    try {
      Files.writeString(
          dir.resolve("meta-data"), "instance-id: " + id + "\nlocal-hostname: " + id + "\n");
      Files.writeString(dir.resolve("user-data"), userData());
      Files.writeString(dir.resolve("network-config"), networkConfig());
      Process builder =
          new ProcessBuilder(
                  "genisoimage",
                  "-quiet",
                  "-output",
                  "seed.iso",
                  "-volid",
                  "cidata",
                  "-joliet",
                  "-rock",
                  "meta-data",
                  "user-data",
                  "network-config")
              .directory(dir.toFile())
              .redirectOutput(ProcessBuilder.Redirect.DISCARD)
              .redirectError(ProcessBuilder.Redirect.DISCARD)
              .start();
      try {
        if (!builder.waitFor(15, TimeUnit.SECONDS) || builder.exitValue() != 0) {
          throw new IOException("genisoimage failed to build NoCloud seed");
        }
      } finally {
        if (builder.isAlive()) builder.destroyForcibly().waitFor();
      }
      return Files.readAllBytes(image);
    } finally {
      for (String name : List.of("meta-data", "user-data", "network-config", "seed.iso")) {
        Files.deleteIfExists(dir.resolve(name));
      }
      Files.delete(dir);
    }
  }
}
