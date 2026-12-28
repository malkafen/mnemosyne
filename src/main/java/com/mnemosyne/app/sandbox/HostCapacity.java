package com.mnemosyne.app.sandbox;

import com.mnemosyne.app.utils.XmlUtil;
import java.util.List;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathFactory;
import org.libvirt.Connect;
import org.libvirt.LibvirtException;

/** Host resources available for new guests, including the host's RAM and storage reserves. */
record HostCapacity(long cpus, long ramMiB, long diskGiB) {
  static HostCapacity read(SandboxStore store, SandboxProfile profile, List<String> features)
      throws Exception {
    Connect connection = store.connection();
    checkCapabilities(connection, features);
    var pool = connection.storagePoolLookupByName(store.pool());
    try {
      return new HostCapacity(
          unusedCpus(connection),
          HostMemory.availableMiB(connection, profile) - HostMemory.RESERVE_MIB,
          (pool.getInfo().available >> 30) - 1);
    } finally {
      pool.free();
    }
  }

  private static long unusedCpus(Connect connection) throws LibvirtException {
    long available = connection.nodeInfo().cpus;
    var domains = connection.listAllDomains(0);
    try {
      for (var domain : domains)
        if (domain.isActive() == 1) available -= domain.getInfo().nrVirtCpu;
      return available;
    } finally {
      for (var domain : domains) domain.free();
    }
  }

  static void checkCapabilities(Connect connection, List<String> required) throws Exception {
    var doc = XmlUtil.parse(connection.getCapabilities());
    var xpath = XPathFactory.newInstance().newXPath();
    if (!(boolean)
        xpath.evaluate(
            "/capabilities/guest/arch[@name='x86_64']/domain[@type='kvm']",
            doc,
            XPathConstants.BOOLEAN)) throw new IllegalStateException("Missing x86_64 KVM support");
    if (required.isEmpty()) return;
    var present = HostCpu.features(connection, doc);
    for (String flag : required) {
      if (!present.contains(flag)) throw new IllegalStateException("Missing CPU feature " + flag);
    }
  }

  /** Maximum number of guests of the requested size that fit this resource snapshot. */
  long fit(SandboxProfile.Specs specs) {
    return Math.min(cpus / specs.cpu(), Math.min(ramMiB / specs.ram(), diskGiB / specs.disk()));
  }
}
