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

  List<Lease> provision(String os, SandboxProfile.Specs specs, int count, boolean dryRun)
      throws Exception {
    return provision(os, specs, count, dryRun, null);
  }

  Lease reset(String id) throws Exception {
    var old = find(id).lease();
    remaining(old);
    var spec =
        profile.resolve(
            old.os(), old.cpu(), old.ram(), old.disk(), (old.expires() - old.created()) + "s");
    return provision(old.os(), spec, 1, false, old).get(0);
  }

  private List<Lease> provision(
      String os, SandboxProfile.Specs specs, int count, boolean dryRun, Lease replacement)
      throws Exception {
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
    String session = UUID.randomUUID().toString();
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
                now.getEpochSecond(),
                replacement == null
                    ? now.plus(specs.ttl()).getEpochSecond()
                    : replacement.expires());
        if (dryRun || replacement != null) {
          new Seed(l.id(), l.cidr(), profile.gateway(), publicKey);
          new Provisioner(connection, l.pool(), l.network())
              .preflight(l.id(), l.uuid(), profile.images().get(os), l.disk());
        }
        if (!dryRun) {
          if (replacement != null) {
            remaining(replacement);
            remove(replacement);
          }
          SandboxCli.event("creating", l);
          new Provisioner(connection, l.pool(), l.network())
              .create(
                  l.id(),
                  l.metadata(),
                  profile.images().get(os),
                  l.cpu(),
                  l.ram(),
                  l.disk(),
                  l.cidr(),
                  profile.gateway(),
                  publicKey);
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
