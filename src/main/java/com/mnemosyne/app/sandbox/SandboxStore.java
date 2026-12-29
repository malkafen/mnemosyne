package com.mnemosyne.app.sandbox;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.Error;
import org.libvirt.LibvirtException;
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
      var lease = Lease.parse(SandboxStoreXml.read(d, persistent ? Domain.XMLFlags.INACTIVE : 0));
      if (persistent && running && !lease.equals(Lease.parse(SandboxStoreXml.read(d, 0))))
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
        if (d.isPersistent() == 1)
          visitor.accept(d, SandboxStoreXml.read(d, Domain.XMLFlags.INACTIVE));
        if (d.isActive() == 1) visitor.accept(d, SandboxStoreXml.read(d, 0));
      }
    } finally {
      for (Domain d : domains) d.free();
    }
  }

  @Override
  public Lease runningGuest(String id) throws Exception {
    Domain d = lookup(id);
    try {
      boolean running = d.isActive() == 1;
      var definition = SandboxStoreXml.read(d, running ? 0 : Domain.XMLFlags.INACTIVE);
      var l =
          Lease.parse(definition)
              .filter(this::owns)
              .filter(lease -> lease.id().equals(id))
              .orElseThrow(() -> new IllegalArgumentException("Sandbox not found in this profile"));
      if (!running || d.isPersistent() != 1)
        throw new IllegalStateException("Sandbox is transient or stopped");
      if (l.expired(Instant.now())) throw new IllegalStateException("Sandbox lease expired");
      l.requireAssigned();
      SandboxStoreXml.verifyNetwork(definition, network);
      SandboxStoreXml.verifyIdentity(SandboxStoreXml.read(d, Domain.XMLFlags.INACTIVE), l, network);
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
      if (Lease.parse(SandboxStoreXml.read(domain, flags)).filter(allowed::contains).isEmpty())
        throw new IllegalStateException("Sandbox lease update could not be verified");
    }
  }

  void exclusive(Lease l, boolean removed) throws Exception {
    visit(
        (d, domain) -> {
          if (removed && (l.uuid().equals(d.getUUIDString()) || l.id().equals(d.getName())))
            throw new IllegalStateException("Domain still present after undefine");
          if (l.uuid().equals(d.getUUIDString())) return;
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
      new SandboxStoreOperation(this, d, l, action, destroy).run();
    } finally {
      d.free();
    }
  }
}
