package com.mnemosyne.app.sandbox;

import com.mnemosyne.app.libvirt.Hypervisor;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.*;
import java.util.*;
import org.libvirt.Connect;

final class SandboxService implements AutoCloseable {
  private final SandboxProfile profile;
  private final Path state;
  final LeaseStore store;
  private final Connect connection;
  private final Duration timeout;

  SandboxService(SandboxProfile p, Path state, Duration timeout) throws Exception {
    profile = p;
    this.state = state;
    this.timeout = timeout;
    if (p.macos() != null) {
      connection = null;
      store = new MacHost(p);
      return;
    }
    connection = Hypervisor.connect(p.user(), p.key(), p.host(), p.port(), false);
    store = new SandboxStore(connection, p.owner(), p.pool(), p.network());
  }

  public void close() throws Exception {
    if (connection != null) connection.close();
  }

  SandboxStore libvirt() {
    if (store instanceof SandboxStore libvirt) return libvirt;
    throw new IllegalArgumentException("This command requires a libvirt profile");
  }

  interface Work<T> {
    T perform() throws Exception;
  }

  <T> T lock(Work<T> work) throws Exception {
    Files.createDirectories(
        state, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    if (Files.isSymbolicLink(state))
      throw new IllegalArgumentException("Unsafe sandbox state directory");
    try (var channel =
            FileChannel.open(
                state.resolve("allocation.lock"),
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
        var lock = channel.lock()) {
      return work.perform();
    }
  }

  Guest guest(Lease l) {
    return new Guest(
        profile.host(),
        profile.port(),
        profile.user(),
        profile.key(),
        profile.guestKey(),
        l.ip(),
        l.id(),
        state,
        profile.macos() == null ? null : profile.macos().directory() + "/" + l.id() + "/ssh.sock");
  }

  // Session workers share one libvirt connection but open independent SSH sessions.
  synchronized Guest sessionGuest(Lease lease) throws Exception {
    if (Thread.interrupted()) throw new InterruptedException();
    if (!lease.equals(store.runningGuest(lease.id())))
      throw new IllegalStateException("Sandbox lease changed");
    return guest(lease);
  }

  List<SandboxStore.Entry> list() throws Exception {
    return store.all().stream().filter(e -> store.owns(e.lease())).toList();
  }

  SandboxStore.Entry find(String id) throws Exception {
    return store.find(id);
  }

  Lease usable(String id) throws Exception {
    var entry = find(id);
    var l = entry.lease();
    l.requireAssigned();
    if (l.expired(Instant.now()) || !entry.running())
      throw new IllegalStateException("Sandbox expired or stopped");
    store.verify(l);
    return l;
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

  record Request(
      String os, SandboxProfile.Specs specs, int count, String name, List<String> labels) {
    Request(String os, SandboxProfile.Specs specs, int count, String name) {
      this(os, specs, count, name, List.of());
    }

    Request {
      labels = List.copyOf(labels);
      if (name != null) {
        if (!labels.isEmpty())
          throw new IllegalArgumentException("Pass only one of --name and --names");
        if (count != 1) throw new IllegalArgumentException("--name requires --count 1");
        SandboxProfile.checkName("--name", name);
      }
      if (!labels.isEmpty() && count != labels.size())
        throw new IllegalArgumentException("--count must match the number of labels");
      for (String label : labels) SandboxProfile.checkName("--names", label);
      if (new HashSet<>(labels).size() != labels.size())
        throw new IllegalArgumentException("Use distinct labels in --names");
    }

    String label(int index) {
      return labels.isEmpty() ? name : labels.get(index);
    }
  }

  List<Lease> provision(Request request, boolean dryRun) throws Exception {
    if (request.count() < 1 || request.count() > profile.limits().maxVMs())
      throw new IllegalArgumentException("Requested count exceeds available sandbox slots");
    if (store instanceof MacHost mac) return mac.provision(request, dryRun);
    return provision(Collections.nCopies(request.count(), request), dryRun, null, Batch.NORMAL);
  }

  private enum Batch {
    NORMAL,
    LAB,
    WARM
  }

  List<Lease> warm(Request request, boolean dryRun) throws Exception {
    return provision(Collections.nCopies(request.count(), request), dryRun, null, Batch.WARM);
  }

  List<Lease> lab(List<Request> roles, boolean dryRun) throws Exception {
    return provision(roles, dryRun, null, Batch.LAB);
  }

  Lease reset(String id) throws Exception {
    libvirt();
    var old = find(id).lease();
    old.requireAssigned();
    remaining(old);
    var spec =
        profile.resolve(
            old.os(), old.cpu(), old.ram(), old.disk(), (old.expires() - old.created()) + "s");
    var request = new Request(old.os(), spec, 1, old.name());
    return provision(
            List.of(request),
            false,
            old,
            old.session().startsWith("lab-") ? Batch.LAB : Batch.NORMAL)
        .get(0);
  }

  private void checkCapacity(List<Request> requests) throws Exception {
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

  private List<Lease> provision(
      List<Request> requests, boolean dryRun, Lease replacement, Batch batch) throws Exception {
    libvirt();
    boolean lab = batch == Batch.LAB;
    var entries = store.all().stream().filter(e -> !e.lease().equals(replacement)).toList();
    var addresses = allocate(profile, entries, requests.size());
    checkCapacity(requests);
    if (!Files.isRegularFile(Path.of(profile.guestKey())))
      throw new IllegalArgumentException("Missing guestKey");
    String publicKey = Files.readString(Path.of(profile.guestKey() + ".pub"));
    String prefix =
        switch (batch) {
          case NORMAL -> "";
          case LAB -> "lab-";
          case WARM -> "warming-";
        };
    String session = replacement == null ? prefix + UUID.randomUUID() : replacement.session();
    if (lab && replacement != null) addresses = resetAddress(replacement, entries);
    List<Member> members = new ArrayList<>();
    for (int i = 0; i < requests.size(); i++) {
      var id = "sb-" + UUID.randomUUID().toString().replace("-", "");
      var request = requests.get(i);
      var provisioner =
          new Provisioner(connection, profile.pool(), profile.network(), request.specs().cpuMode());
      if (lab && !dryRun && replacement == null)
        provisioner.preflight(
            id, Lease.uuid(id), profile.images().get(request.os()), request.specs().disk());
      members.add(new Member(id, addresses.get(i), request, provisioner));
    }
    var hosts = lab ? hosts(members, entries, session) : List.<String>of();
    return create(new Group(members, session, hosts), publicKey, dryRun, replacement);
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
      if (store.owns(l) && session.equals(l.session())) hosts.add(l.ip() + " " + l.name());
    }
    return hosts;
  }

  private record Member(String id, String address, Request request, Provisioner provisioner) {}

  private record Group(List<Member> members, String session, List<String> hosts) {}

  private List<Lease> create(Group group, String publicKey, boolean dryRun, Lease replacement)
      throws Exception {
    List<Lease> created = new ArrayList<>();
    try {
      for (var member : group.members()) {
        var request = member.request();
        var specs = request.specs();
        var os = request.os();
        var now = Instant.now();
        var l =
            new Lease(
                member.id(),
                profile.owner(),
                group.session(),
                profile.pool(),
                profile.network(),
                os,
                member.address(),
                specs.cpu(),
                specs.ram(),
                specs.disk(),
                replacement == null ? now.getEpochSecond() : replacement.created(),
                replacement == null
                    ? now.plus(specs.ttl()).getEpochSecond()
                    : replacement.expires(),
                request.label(created.size()));
        var seed = new Seed(l.id(), l.cidr(), profile.gateway(), profile.dns(), publicKey);
        if (!group.hosts().isEmpty()) seed = seed.withHosts(group.hosts());
        var provisioner = member.provisioner();
        if (dryRun || replacement != null) {
          provisioner.preflight(l.id(), l.uuid(), profile.images().get(os), l.disk());
        }
        if (!dryRun) {
          if (replacement != null) {
            remaining(replacement);
            remove(replacement);
          }
          SandboxCli.event("creating", l);
          provisioner.create(seed, l.metadata(), profile.images().get(os), specs);
        }
        created.add(l);
      }
      return created;
    } catch (Exception failure) {
      if (dryRun) throw failure;
      rollback(created, failure);
      throw failure;
    }
  }

  private void rollback(List<Lease> created, Exception failure) {
    for (var l : created) {
      try {
        remove(l);
      } catch (Exception e) {
        failure.addSuppressed(e);
        SandboxCli.event("cleanup_failed", l);
      }
    }
  }

  void ready(Lease l) throws Exception {
    guest(l).awaitReady(remaining(l));
  }

  Duration remaining(Lease l) {
    return bounded(timeout, l, Instant.now());
  }

  static Duration bounded(Duration timeout, Lease l, Instant now) {
    var left = Duration.between(now, Instant.ofEpochSecond(l.expires()));
    if (left.isNegative() || left.isZero())
      throw new IllegalStateException("Sandbox lease expired");
    return left.compareTo(timeout) < 0 ? left : timeout;
  }

  void previewRemoval(Lease l) throws Exception {
    store.verify(l);
  }

  void removeAfterRun(Lease original) throws Exception {
    var current = find(original.id()).lease();
    if (!current.includes(original)) throw new IllegalStateException("Sandbox ownership changed");
    remove(current);
  }

  void remove(Lease l) throws Exception {
    store.destroy(l);
    guest(l).forget();
    SandboxCli.event("destroyed", l);
  }

  void checkSnapshotSpace(Lease l) throws Exception {
    var pool = libvirt().connection().storagePoolLookupByName(l.pool());
    try {
      if (pool.getInfo().available / (1L << 20) < ((long) l.disk() + 1) * 1024 + l.ram())
        throw new IllegalStateException("Insufficient pool space for snapshot");
    } finally {
      pool.free();
    }
  }
}
