package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.libvirt.Connect;
import org.libvirt.LibvirtException;

class SandboxExtendIT {
  @Test
  void extensionUpdatesLiveAndPersistentLeases() throws Exception {
    Connect connection;
    try {
      connection = new Connect("test:///default");
    } catch (UnsatisfiedLinkError | NoClassDefFoundError | LibvirtException e) {
      if ("true".equals(System.getenv("CI"))) throw new IllegalStateException(e);
      Assumptions.abort("libvirt test driver unavailable");
      return;
    }
    try {
      long now = Instant.now().getEpochSecond();
      var lease =
          new Lease(
              "sb-" + "ab".repeat(16),
              "ci",
              "job",
              "default-pool",
              "default",
              "debian",
              "192.0.2.10/24",
              1,
              1024,
              10,
              now,
              now + 60,
              "client");
      defineGuest(connection, lease);
      var store = new SandboxStore(connection, lease.owner(), lease.pool(), lease.network());
      assertEquals(lease, store.runningGuest(lease.id()));
      var expected = lease.extend(Duration.ofSeconds(30), Duration.ofMinutes(2));
      assertEquals(
          expected, store.extend(lease.id(), Duration.ofSeconds(30), Duration.ofMinutes(2)));
      assertEquals(expected, store.runningGuest(lease.id()));
    } finally {
      connection.close();
    }
  }

  private static void defineGuest(Connect connection, Lease lease) throws Exception {
    var pool = connection.storagePoolLookupByName(lease.pool());
    try {
      for (String disk : List.of(lease.root(), lease.seed())) {
        pool.storageVolCreateXML(
                "<volume><name>" + disk + "</name><capacity>1024</capacity></volume>", 0)
            .free();
      }
    } finally {
      pool.free();
    }
    var domain =
        connection.domainDefineXML(
            """
          <domain type='test'>
            <name>%s</name><uuid>%s</uuid>%s
            <memory unit='MiB'>1024</memory><os><type>hvm</type></os>
            <devices>
              <interface type='network'><source network='default'/></interface>
              <disk type='file'><source file='/default-pool/%s'/><target dev='vda'/></disk>
              <disk type='file'><source file='/default-pool/%s'/><target dev='vdb'/></disk>
            </devices>
          </domain>
          """
                .formatted(lease.id(), lease.uuid(), lease.metadata(), lease.root(), lease.seed()));
    try {
      domain.create();
    } finally {
      domain.free();
    }
  }
}
