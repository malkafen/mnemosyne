package com.mnemosyne.app.sandbox;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import org.libvirt.Connect;

record SandboxProvisioning(SandboxService service, SandboxProfile profile, Connect connection) {
  enum Batch {
    NORMAL(""),
    LAB("lab-"),
    WARM("warming-");

    private final String prefix;

    Batch(String prefix) {
      this.prefix = prefix;
    }

    String session(Lease replacement) {
      return replacement == null ? prefix + UUID.randomUUID() : replacement.session();
    }
  }

  static List<String> allocate(
      SandboxProfile profile, List<SandboxStore.Entry> entries, int count) {
    if (count < 1 || count > profile.limits().maxVMs() - entries.size())
      throw new IllegalArgumentException("Requested count exceeds available sandbox slots");
    Set<String> used = new HashSet<>();
    for (var e : entries)
      if (profile.network().equals(e.lease().network())) used.add(e.lease().ip());
    var free =
        profile.addresses().stream()
            .filter(a -> !used.contains(a.split("/")[0]))
            .limit(count)
            .toList();
    if (free.size() != count)
      throw new IllegalStateException("Insufficient free sandbox addresses");
    return free;
  }

  private void checkCapacity(List<SandboxRequest> requests) throws Exception {
    long disk = requests.stream().mapToLong(r -> r.specs().disk()).sum();
    long ram = requests.stream().mapToLong(r -> r.specs().ram()).sum();
    var pool = connection.storagePoolLookupByName(profile.pool());
    try {
      if (pool.getInfo().available / (1L << 30) - 1 < disk)
        throw new IllegalStateException("Insufficient pool space with 1 GiB reserve");
    } finally {
      pool.free();
    }
    if (HostMemory.availableMiB(connection, profile) - HostMemory.RESERVE_MIB < ram)
      throw new IllegalStateException("Insufficient host RAM with 1 GiB reserve");
  }

  List<Lease> provision(
      List<SandboxRequest> requests, boolean dryRun, Lease replacement, Batch batch)
      throws Exception {
    service.libvirt();
    boolean lab = batch == Batch.LAB;
    var entries = service.store.all().stream().filter(e -> !e.lease().equals(replacement)).toList();
    var addresses = allocate(profile, entries, requests.size());
    checkCapacity(requests);
    if (!Files.isRegularFile(Path.of(profile.guestKey())))
      throw new IllegalArgumentException("Missing guestKey");
    String publicKey = Files.readString(Path.of(profile.guestKey() + ".pub"));
    String session = batch.session(replacement);
    if (lab && replacement != null) addresses = resetAddress(replacement, entries);
    var members = prepareMembers(requests, addresses, lab && !dryRun && replacement == null);
    var hosts = lab ? hosts(members, entries, session) : List.<String>of();
    return create(new Group(members, session, hosts), publicKey, dryRun, replacement);
  }

  private List<Member> prepareMembers(
      List<SandboxRequest> requests, List<String> addresses, boolean preflight) throws Exception {
    List<Member> members = new ArrayList<>();
    for (int i = 0; i < requests.size(); i++) {
      var id = "sb-" + UUID.randomUUID().toString().replace("-", "");
      var request = requests.get(i);
      var provisioner =
          new Provisioner(connection, profile.pool(), profile.network(), request.specs().cpuMode());
      if (preflight)
        provisioner.preflight(
            id, Lease.uuid(id), profile.images().get(request.os()), request.specs().disk());
      members.add(new Member(id, addresses.get(i), request, provisioner));
    }
    return members;
  }

  private List<String> resetAddress(Lease replacement, List<SandboxStore.Entry> entries) {
    if (!profile.addresses().contains(replacement.cidr())
        || entries.stream()
            .map(SandboxStore.Entry::lease)
            .anyMatch(
                l -> l.network().equals(profile.network()) && l.ip().equals(replacement.ip())))
      throw new IllegalStateException("Lab address unavailable for reset");
    return List.of(replacement.cidr());
  }

  private List<String> hosts(
      List<Member> members, List<SandboxStore.Entry> entries, String session) {
    List<String> hosts = new ArrayList<>();
    for (var member : members)
      hosts.add(member.address().split("/")[0] + " " + member.request().name());
    for (var e : entries) {
      var l = e.lease();
      if (service.store.owns(l) && session.equals(l.session())) hosts.add(l.ip() + " " + l.name());
    }
    return hosts;
  }

  private record Member(
      String id, String address, SandboxRequest request, Provisioner provisioner) {}

  private record Group(List<Member> members, String session, List<String> hosts) {}

  private List<Lease> create(Group group, String publicKey, boolean dryRun, Lease replacement)
      throws Exception {
    List<Lease> created = new ArrayList<>();
    try {
      for (var member : group.members()) {
        var l = lease(member, group.session(), replacement, created.size());
        var seed = new Seed(l.id(), l.cidr(), profile.gateway(), profile.dns(), publicKey);
        if (!group.hosts().isEmpty()) seed = seed.withHosts(group.hosts());
        provisionMember(member, l, seed, dryRun, replacement);
        created.add(l);
      }
      return created;
    } catch (Exception failure) {
      if (dryRun) throw failure;
      rollback(created, failure);
      throw failure;
    }
  }

  private Lease lease(Member member, String session, Lease replacement, int index) {
    var request = member.request();
    var specs = request.specs();
    var os = request.os();
    var now = Instant.now();
    return new Lease(
        member.id(),
        profile.owner(),
        session,
        profile.pool(),
        profile.network(),
        os,
        member.address(),
        specs.cpu(),
        specs.ram(),
        specs.disk(),
        replacement == null ? now.getEpochSecond() : replacement.created(),
        replacement == null ? now.plus(specs.ttl()).getEpochSecond() : replacement.expires(),
        request.label(index));
  }

  private void provisionMember(Member member, Lease l, Seed seed, boolean dryRun, Lease replacement)
      throws Exception {
    var provisioner = member.provisioner();
    var os = member.request().os();
    var specs = member.request().specs();
    if (dryRun || replacement != null) {
      provisioner.preflight(l.id(), l.uuid(), profile.images().get(os), l.disk());
    }
    if (!dryRun) {
      if (replacement != null) {
        service.remaining(replacement);
        service.remove(replacement);
      }
      SandboxCli.event("creating", l);
      provisioner.create(seed, l.metadata(), profile.images().get(os), specs);
    }
  }

  private void rollback(List<Lease> created, Exception failure) {
    for (var l : created) {
      try {
        service.remove(l);
      } catch (Exception e) {
        failure.addSuppressed(e);
        SandboxCli.event("cleanup_failed", l);
      }
    }
  }
}
