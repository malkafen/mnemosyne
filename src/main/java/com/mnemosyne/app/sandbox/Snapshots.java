package com.mnemosyne.app.sandbox;

import static com.mnemosyne.app.sandbox.SandboxXml.children;
import static com.mnemosyne.app.sandbox.SandboxXml.one;

import com.mnemosyne.app.utils.XmlUtil;
import java.util.ArrayList;
import java.util.List;
import org.libvirt.Domain;
import org.libvirt.DomainInfo;
import org.libvirt.DomainSnapshot;
import org.w3c.dom.Element;

/** Internal checkpoints of a sandbox whose ownership and storage SandboxStore has verified. */
final class Snapshots {
  private static final String PREFIX = "mnem-";

  private Snapshots() {}

  static void create(Domain domain, Lease lease, String name) throws Exception {
    String id = snapshotId(name);
    if (list(domain, lease).contains(name))
      throw new IllegalArgumentException("Snapshot already exists");
    if (domain.getInfo().state != DomainInfo.DomainState.VIR_DOMAIN_RUNNING)
      throw new IllegalStateException("Snapshot requires a running sandbox");
    String xml =
        """
        <domainsnapshot>
          <name>%s</name><description>%s</description>
          <memory snapshot='internal'/>
          <disks>
            <disk name='vda' snapshot='internal'/>
            <disk name='vdb' snapshot='no'/>
          </disks>
        </domainsnapshot>
        """
            .formatted(id, marker(lease));
    domain.snapshotCreateXML(xml).free();
  }

  static void restore(Domain domain, Lease lease, String name) throws Exception {
    String id = snapshotId(name);
    if (!list(domain, lease).contains(name))
      throw new IllegalArgumentException("Unknown sandbox snapshot");
    apply(
        domain,
        lease,
        id,
        (snapshot, saved) -> {
          domain.revertToSnapshot(snapshot);
          // Revert can also restore the guest metadata from before a lease extension.
          if (!saved.equals(lease)) SandboxStore.writeLease(domain, saved, lease);
        });
  }

  static void clear(Domain domain, Lease lease) throws Exception {
    // Validate the entire set before deleting anything. A concurrent addition must block undefine.
    for (String name : list(domain, lease)) {
      apply(domain, lease, snapshotId(name), (snapshot, saved) -> snapshot.delete(0));
    }
    require(domain.snapshotNum() == 0);
  }

  static List<String> list(Domain domain, Lease lease) throws Exception {
    var names = new ArrayList<String>();
    DiskPaths paths = current(domain, lease);
    for (String id : domain.snapshotListNames()) {
      require(id.startsWith(PREFIX));
      String name = id.substring(PREFIX.length());
      require(snapshotId(name).equals(id));
      DomainSnapshot snapshot = domain.snapshotLookupByName(id);
      try {
        verify(snapshot, lease, id, paths);
      } finally {
        snapshot.free();
      }
      names.add(name);
    }
    require(names.size() == domain.snapshotNum());
    return names.stream().sorted().toList();
  }

  private interface Action {
    void run(DomainSnapshot snapshot, Lease saved) throws Exception;
  }

  private static void apply(Domain domain, Lease lease, String id, Action action) throws Exception {
    DomainSnapshot snapshot = domain.snapshotLookupByName(id);
    try {
      var saved = verify(snapshot, lease, id, current(domain, lease));
      action.run(snapshot, saved);
    } finally {
      snapshot.free();
    }
  }

  private static String snapshotId(String name) {
    if (name == null || !name.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,62}"))
      throw new IllegalArgumentException(
          "Use a snapshot name of 1-63 letters, digits, dots, underscores or hyphens, starting with a letter or digit");
    return PREFIX + name;
  }

  private static String marker(Lease l) {
    return Lease.MANAGER + ":" + l.id();
  }

  private static DiskPaths current(Domain domain, Lease lease) throws Exception {
    require(lease.uuid().equals(domain.getUUIDString()) && domain.isPersistent() == 1);
    DiskPaths paths =
        inspect(
            XmlUtil.parse(domain.getXMLDesc(Domain.XMLFlags.INACTIVE)).getDocumentElement(), lease);
    if (domain.isActive() == 1) {
      var live = inspect(XmlUtil.parse(domain.getXMLDesc(0)).getDocumentElement(), lease);
      live.check(paths);
      return live;
    }
    if (paths.backing().isEmpty()) {
      var volume = domain.getConnect().storageVolLookupByPath(paths.root());
      try {
        var xml = XmlUtil.parse(volume.getXMLDesc(0)).getDocumentElement();
        var base = one(one(xml, "backingStore"), "path").getTextContent();
        require(base.startsWith("/"));
        return new DiskPaths(paths.root(), paths.seed(), List.of(base));
      } finally {
        volume.free();
      }
    }
    return paths;
  }

  private static Lease verify(DomainSnapshot snapshot, Lease lease, String id, DiskPaths paths)
      throws Exception {
    Element xml = XmlUtil.parse(snapshot.getXMLDesc(0)).getDocumentElement();
    require(
        "domainsnapshot".equals(xml.getTagName())
            && id.equals(one(xml, "name").getTextContent())
            && marker(lease).equals(one(xml, "description").getTextContent())
            && "running".equals(one(xml, "state").getTextContent())
            && "internal".equals(one(xml, "memory").getAttribute("snapshot"))
            && !one(xml, "memory").hasAttribute("file"));
    verifyDiskPolicies(xml);
    var snapshotDomain = one(xml, "domain");
    var savedLease =
        Lease.parse(snapshotDomain)
            .filter(lease::includes)
            .orElseThrow(
                () -> new IllegalStateException("Foreign or changed sandbox snapshot lease"));
    paths.check(inspect(snapshotDomain, savedLease));
    // libvirt may retain a separate persistent definition in a live snapshot.
    if (!children(xml, null, "inactiveDomain").isEmpty()) {
      var saved = one(xml, "inactiveDomain");
      var domain = (Element) saved.getOwnerDocument().renameNode(saved, null, "domain");
      paths.check(inspect(domain, savedLease));
    }
    return savedLease;
  }

  private static void verifyDiskPolicies(Element xml) {
    var disks = children(one(xml, "disks"), null, "disk");
    require(disks.size() == 2);
    for (int i = 0; i < 2; i++) {
      var disk = disks.get(i);
      require(
          (i == 0 ? "vda" : "vdb").equals(disk.getAttribute("name"))
              && (i == 0 ? "internal" : "no").equals(disk.getAttribute("snapshot"))
              && children(disk, null, "source").isEmpty());
    }
  }

  private record DiskPaths(String root, String seed, List<String> backing) {
    // The persistent definition may omit the backing chain QEMU discovers at boot.
    void check(DiskPaths saved) {
      require(
          root.equals(saved.root)
              && seed.equals(saved.seed)
              && (saved.backing.isEmpty() || backing.equals(saved.backing)));
    }
  }

  private static DiskPaths inspect(Element domain, Lease lease) {
    require(Lease.parse(domain).filter(lease::equals).isPresent());
    Element devices = one(domain, "devices");
    require(
        lease.network().equals(one(one(devices, "interface"), "source").getAttribute("network")));
    require(
        children(devices, null, "filesystem").isEmpty()
            && children(devices, null, "hostdev").isEmpty());
    var disks = children(devices, null, "disk");
    require(disks.size() == 2);
    String root = diskPath(disks.get(0), "vda", "qcow2", false);
    String seed = diskPath(disks.get(1), "vdb", "raw", true);
    require(root.endsWith("/" + lease.root()) && seed.endsWith("/" + lease.seed()));
    require(backingChain(disks.get(1)).isEmpty());
    return new DiskPaths(root, seed, backingChain(disks.get(0)));
  }

  private static List<String> backingChain(Element disk) {
    var chain = new ArrayList<String>();
    while (!children(disk, null, "backingStore").isEmpty()) {
      disk = one(disk, "backingStore");
      if (!disk.hasAttribute("type") && children(disk, null, "source").isEmpty()) break;
      require("file".equals(disk.getAttribute("type")));
      String path = one(disk, "source").getAttribute("file");
      require(path.startsWith("/"));
      chain.add(path);
    }
    return chain;
  }

  private static String diskPath(Element disk, String target, String format, boolean readOnly) {
    require(
        "file".equals(disk.getAttribute("type"))
            && "disk".equals(disk.getAttribute("device"))
            && disk.getElementsByTagName("dataStore").getLength() == 0
            && children(disk, null, "shareable").isEmpty()
            && children(disk, null, "mirror").isEmpty()
            && target.equals(one(disk, "target").getAttribute("dev"))
            && format.equals(one(disk, "driver").getAttribute("type"))
            && children(disk, null, "readonly").size() == (readOnly ? 1 : 0));
    return one(disk, "source").getAttribute("file");
  }

  private static void require(boolean safe) {
    if (!safe)
      throw new IllegalStateException(
          "Foreign or changed sandbox snapshot or domain, refusing operation");
  }
}
