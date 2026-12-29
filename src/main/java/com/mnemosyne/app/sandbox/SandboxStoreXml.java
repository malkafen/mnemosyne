package com.mnemosyne.app.sandbox;

import static com.mnemosyne.app.sandbox.SandboxXml.children;
import static com.mnemosyne.app.sandbox.SandboxXml.one;

import com.mnemosyne.app.utils.XmlUtil;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.libvirt.Domain;
import org.w3c.dom.Element;

final class SandboxStoreXml {
  private SandboxStoreXml() {}

  static Element read(Domain domain, int flags) throws Exception {
    return XmlUtil.parse(domain.getXMLDesc(flags)).getDocumentElement();
  }

  static void verifyIdentity(Element domain, Lease lease, String network) {
    if (!Lease.parse(domain).filter(lease::equals).isPresent())
      throw new IllegalStateException("Sandbox ownership changed");
    verifyNetwork(domain, network);
  }

  static void verifyNetwork(Element domain, String network) {
    var devices = one(domain, "devices");
    if (!one(one(devices, "interface"), "source").getAttribute("network").equals(network))
      throw new IllegalStateException("Sandbox network changed");
  }

  static void verifyDomain(Element domain, Lease lease, String network, String root, String seed) {
    verifyIdentity(domain, lease, network);
    var disks = children(one(domain, "devices"), null, "disk");
    Set<String> expected = new HashSet<>(List.of(root, seed));
    if (disks.size() != 2) throw new IllegalStateException("Unexpected sandbox disk count");
    for (var disk : disks) {
      if (!"file".equals(disk.getAttribute("type"))
          || !expected.remove(one(disk, "source").getAttribute("file")))
        throw new IllegalStateException("Unexpected sandbox disk path");
    }
  }
}
