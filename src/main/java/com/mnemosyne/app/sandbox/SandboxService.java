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
  final SandboxStore store;
  private final Connect connection;
  private final Duration timeout;

  SandboxService(SandboxProfile p, Path state, Duration timeout) throws Exception {
    profile = p;
    this.state = state;
    this.timeout = timeout;
    connection = Hypervisor.connect(p.user(), p.key(), p.host(), p.port(), false);
    store = new SandboxStore(connection, p.owner(), p.pool(), p.network());
  }

  public void close() throws Exception {
    connection.close();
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
        state);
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
    Lease.uuid(id);
    return list().stream()
        .filter(e -> e.lease().id().equals(id))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException("Sandbox not found in this profile"));
  }

  Lease usable(String id) throws Exception {
    var entry = find(id);
    var l = entry.lease();
    if (l.expired(Instant.now()) || !entry.running())
      throw new IllegalStateException("Sandbox expired or stopped");
    store.checked(l, d -> {});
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
    return provision(request, dryRun, null);
  }

  Lease reset(String id) throws Exception {
    var old = find(id).lease();
    remaining(old);
    var spec =
        profile.resolve(
            old.os(), old.cpu(), old.ram(), old.disk(), (old.expires() - old.created()) + "s");
    return provision(new Request(old.os(), spec, 1, old.name()), false, old).get(0);
  }

  private List<Lease> provision(Request request, boolean dryRun, Lease replacement)
      throws Exception {
    var specs = request.specs();
    int count = request.count();
    String os = request.os();
    var entries = store.all().stream().filter(e -> !e.lease().equals(replacement)).toList();
    var addresses = allocate(profile, entries, count);
    var pool = connection.storagePoolLookupByName(profile.pool());
    try {
      if (pool.getInfo().available / (1L << 30) - 1 < (long) specs.disk() * count)
        throw new IllegalStateException("Insufficient pool space with 1 GiB reserve");
    } finally {
      pool.free();
    }
    if (connection.getFreeMemory() / (1L << 20) - 1024 < (long) specs.ram() * count)
      throw new IllegalStateException("Insufficient host RAM with 1 GiB reserve");
    if (!Files.isRegularFile(Path.of(profile.guestKey())))
      throw new IllegalArgumentException("Missing guestKey");
    String publicKey = Files.readString(Path.of(profile.guestKey() + ".pub"));
    String session = replacement == null ? UUID.randomUUID().toString() : replacement.session();
    List<Lease> created = new ArrayList<>();
    try {
      for (String address : addresses) {
        var now = Instant.now();
        var l =
            new Lease(
                "sb-" + UUID.randomUUID().toString().replace("-", ""),
                profile.owner(),
                session,
                profile.pool(),
                profile.network(),
                os,
                address,
                specs.cpu(),
                specs.ram(),
                specs.disk(),
                replacement == null ? now.getEpochSecond() : replacement.created(),
                replacement == null
                    ? now.plus(specs.ttl()).getEpochSecond()
                    : replacement.expires(),
                request.label(created.size()));
        var seed = new Seed(l.id(), l.cidr(), profile.gateway(), profile.dns(), publicKey);
        var provisioner = new Provisioner(connection, l.pool(), l.network());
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
      for (var l : created)
        try {
          remove(l);
        } catch (Exception e) {
          failure.addSuppressed(e);
          SandboxCli.event("cleanup_failed", l);
        }
      throw failure;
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
    store.checked(l, d -> {});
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
    var pool = connection.storagePoolLookupByName(l.pool());
    try {
      if (pool.getInfo().available / (1L << 20) < ((long) l.disk() + 1) * 1024 + l.ram())
        throw new IllegalStateException("Insufficient pool space for snapshot");
    } finally {
      pool.free();
    }
  }
}
