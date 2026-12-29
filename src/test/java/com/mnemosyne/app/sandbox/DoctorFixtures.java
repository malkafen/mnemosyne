package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.libvirt.Hypervisor;
import java.nio.file.*;
import java.time.Instant;
import org.junit.jupiter.api.*;
import org.libvirt.*;
import org.mockito.MockedStatic;

final class DoctorFixtures {
  private DoctorFixtures() {}

  static final String ID = SandboxCliTest.L.id();
  static final String HOST =
      """
      <capabilities><host><cpu><feature name='vmx'/><feature name='avx2'/></cpu></host>
      <guest><arch name='x86_64'><domain type='kvm'/></arch></guest></capabilities>
      """;

  static Connect readyHost(MockedStatic<Hypervisor> hypervisor) throws Exception {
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

  static Domain runningGuest(Connect conn) throws Exception {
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
}
