package com.mnemosyne.app.sandbox;

import static com.mnemosyne.app.sandbox.Lease.*;

import com.mnemosyne.app.utils.XmlUtil;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.Error;
import org.libvirt.LibvirtException;
import org.libvirt.StorageVol;
import org.w3c.dom.Element;

/** Reads leases from libvirt and confines destructive operations to verified sandbox resources. */
record SandboxStore(Connect connection, String owner, String pool, String network)
    implements LeaseStore {
  record Entry(Lease lease, boolean running) {}

  @Override
  public boolean owns(Lease l) {
    return owner.equals(l.owner()) && pool.equals(l.pool()) && network.equals(l.network());
  }

  private Domain lookup(String id) throws LibvirtException {
    try {
      return connection.domainLookupByUUIDString(Lease.uuid(id));
    } catch (LibvirtException e) {
      if (e.getError() != null && e.getError().getCode() == Error.ErrorNumber.VIR_ERR_NO_DOMAIN)
        throw new IllegalArgumentException("Sandbox not found in this profile", e);
      throw e;
    }
  }

  @Override
  public List<Entry> all() throws Exception {
    List<Entry> leases = new ArrayList<>();
    Map<String, Optional<Lease>> seen = new HashMap<>();
    visit(
        (d, xml) -> {
          var lease = Lease.parse(xml);
          var previous = seen.put(d.getUUIDString(), lease);
          if (previous != null && !previous.equals(lease))
            throw new IllegalStateException("Active and persistent leases disagree");
          if (lease.isPresent()) {
            var l = lease.get();
            if (!l.uuid().equals(d.getUUIDString()))
              throw new IllegalStateException("Unexpected sandbox UUID");
            if (previous == null) leases.add(new Entry(l, d.isActive() == 1));
          }
        });
    return leases;
  }

  @Override
  public Entry find(String id) throws Exception {
    Domain d = lookup(id);
    try {
      boolean persistent = d.isPersistent() == 1;
      boolean running = d.isActive() == 1;
      var lease = Lease.parse(xml(d, persistent ? Domain.XMLFlags.INACTIVE : 0));
      if (persistent && running && !lease.equals(Lease.parse(xml(d, 0))))
        throw new IllegalStateException("Active and persistent leases disagree");
      var owned =
          lease
              .filter(this::owns)
              .filter(l -> l.id().equals(id))
              .orElseThrow(() -> new IllegalArgumentException("Sandbox not found in this profile"));
      if (!owned.uuid().equals(d.getUUIDString()))
        throw new IllegalStateException("Unexpected sandbox UUID");
      return new Entry(owned, running);
    } finally {
      d.free();
    }
  }

  private interface Visitor {
    void accept(Domain d, Element xml) throws Exception;
  }

  private void visit(Visitor visitor) throws Exception {
    Domain[] domains = connection.listAllDomains(0);
    try {
      for (Domain d : domains) {
        if (d.isPersistent() == 1) visitor.accept(d, xml(d, Domain.XMLFlags.INACTIVE));
        if (d.isActive() == 1) visitor.accept(d, xml(d, 0));
      }
    } finally {
      for (Domain d : domains) d.free();
    }
  }

  private static Element xml(Domain d, int flags) throws Exception {
    return XmlUtil.parse(d.getXMLDesc(flags)).getDocumentElement();
  }

  @Override
  public Lease runningGuest(String id) throws Exception {
    Domain d = lookup(id);
    try {
      boolean running = d.isActive() == 1;
      var definition = xml(d, running ? 0 : Domain.XMLFlags.INACTIVE);
      var l =
          Lease.parse(definition)
              .filter(this::owns)
              .filter(lease -> lease.id().equals(id))
              .orElseThrow(() -> new IllegalArgumentException("Sandbox not found in this profile"));
      if (!running || d.isPersistent() != 1)
        throw new IllegalStateException("Sandbox is transient or stopped");
      if (l.expired(Instant.now())) throw new IllegalStateException("Sandbox lease expired");
      l.requireAssigned();
      verifyNetwork(definition);
      verifyIdentity(xml(d, Domain.XMLFlags.INACTIVE), l);
      return l;
    } finally {
      d.free();
    }
  }

  @Override
  public Lease extend(String id, Duration extra, Duration maximum) throws Exception {
    var lease = runningGuest(id);
    var next = lease.extend(extra, maximum);
    checked(
        lease,
        d -> {
          if (lease.expired(Instant.now()))
            throw new IllegalStateException("Sandbox lease expired");
          writeLease(d, lease, next);
        });
    return next;
  }

  static void writeLease(Domain domain, Lease previous, Lease lease) throws Exception {
    if (domain.isActive() != 1
        || domain.isPersistent() != 1
        || !lease.uuid().equals(domain.getUUIDString()))
      throw new IllegalStateException("Expected a running persistent sandbox");
    verifyLeases(domain, List.of(previous, lease));
    domain.setMetadata(
        Domain.MetadataType.ELEMENT,
        lease.metadataElement(),
        "m",
        Lease.NS,
        Domain.ModificationImpact.CONFIG | Domain.ModificationImpact.LIVE);
    verifyLeases(domain, List.of(lease));
  }

  private static void verifyLeases(Domain domain, List<Lease> allowed) throws Exception {
    for (int flags : new int[] {0, Domain.XMLFlags.INACTIVE}) {
      if (Lease.parse(xml(domain, flags)).filter(allowed::contains).isEmpty())
        throw new IllegalStateException("Sandbox lease update could not be verified");
    }
  }

  private void verifyIdentity(Element domain, Lease l) {
    if (!Lease.parse(domain).filter(l::equals).isPresent())
      throw new IllegalStateException("Sandbox ownership changed");
    verifyNetwork(domain);
  }

  private void verifyNetwork(Element domain) {
    var dev = one(domain, "devices");
    if (!one(one(dev, "interface"), "source").getAttribute("network").equals(network))
      throw new IllegalStateException("Sandbox network changed");
  }

  private void verify(Element domain, Lease l, String root, String seed) {
    verifyIdentity(domain, l);
    var disks = children(one(domain, "devices"), null, "disk");
    Set<String> expected = new HashSet<>(List.of(root, seed));
    if (disks.size() != 2) throw new IllegalStateException("Unexpected sandbox disk count");
    for (var disk : disks) {
      if (!"file".equals(disk.getAttribute("type"))
          || !expected.remove(one(disk, "source").getAttribute("file")))
        throw new IllegalStateException("Unexpected sandbox disk path");
    }
  }

  private void exclusive(Lease l, boolean removed) throws Exception {
    visit(
        (d, domain) -> {
          if (removed && (l.uuid().equals(d.getUUIDString()) || l.id().equals(d.getName())))
            throw new IllegalStateException("Domain still present after undefine");
          if (!l.uuid().equals(d.getUUIDString())) {
            // A volume can be referenced by file, by pool/name, or as a backing store.
            var sources = domain.getElementsByTagName("source");
            for (int i = 0; i < sources.getLength(); i++) {
              var attributes = sources.item(i).getAttributes();
              for (int j = 0; j < attributes.getLength(); j++) {
                var value = attributes.item(j).getNodeValue();
                if (value.contains(l.root()) || value.contains(l.seed()))
                  throw new IllegalStateException("Another domain uses a sandbox volume");
              }
            }
          }
        });
  }

  interface Action {
    void run(Domain d) throws Exception;
  }

  @Override
  public void verify(Lease lease) throws Exception {
    checked(lease, d -> {});
  }

  void checked(Lease l, Action action) throws Exception {
    operate(l, action, false);
  }

  @Override
  public void destroy(Lease l) throws Exception {
    operate(l, null, true);
  }

  private void operate(Lease l, Action action, boolean destroy) throws Exception {
    if (!owns(l)) throw new IllegalArgumentException("Sandbox is outside this profile");
    Domain d = connection.domainLookupByUUIDString(l.uuid());
    try {
      if (!d.getUUIDString().equals(l.uuid())
          || !d.getName().equals(l.id())
          || d.isPersistent() != 1)
        throw new IllegalStateException("Refusing unverified sandbox identity");
      var storage = connection.storagePoolLookupByName(pool);
      try {
        var root = storage.storageVolLookupByName(l.root());
        try {
          var seed = storage.storageVolLookupByName(l.seed());
          try {
            String a = path(root, l.root()), b = path(seed, l.seed());
            verify(xml(d, Domain.XMLFlags.INACTIVE), l, a, b);
            if (d.isActive() == 1) verify(xml(d, 0), l, a, b);
            exclusive(l, false);
            if (!destroy) {
              action.run(d);
              return;
            }
            if (d.snapshotNum() != 0) Snapshots.clear(d, l);
            if (d.isActive() == 1) d.destroy();
            verify(xml(d, Domain.XMLFlags.INACTIVE), l, a, b);
            if (d.isActive() != 0) throw new IllegalStateException("Sandbox is still active");
            d.undefine();
            exclusive(l, true);
            root.delete(0);
            seed.delete(0);
          } finally {
            seed.free();
          }
        } finally {
          root.free();
        }
      } finally {
        storage.free();
      }
    } finally {
      d.free();
    }
  }

  private static String path(StorageVol v, String name) throws Exception {
    String path = v.getPath();
    if (!name.equals(v.getName()) || !path.startsWith("/") || !path.endsWith("/" + name))
      throw new IllegalStateException("Unexpected sandbox volume");
    return path;
  }
}
