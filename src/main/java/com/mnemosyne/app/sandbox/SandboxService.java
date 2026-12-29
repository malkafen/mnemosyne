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

  List<Lease> provision(SandboxRequest request, boolean dryRun) throws Exception {
    if (request.count() < 1 || request.count() > profile.limits().maxVMs())
      throw new IllegalArgumentException("Requested count exceeds available sandbox slots");
    if (store instanceof MacHost mac) return mac.provision(request, dryRun);
    return new SandboxProvisioning(this, profile, connection)
        .provision(
            Collections.nCopies(request.count(), request),
            dryRun,
            null,
            SandboxProvisioning.Batch.NORMAL);
  }

  List<Lease> warm(SandboxRequest request, boolean dryRun) throws Exception {
    return new SandboxProvisioning(this, profile, connection)
        .provision(
            Collections.nCopies(request.count(), request),
            dryRun,
            null,
            SandboxProvisioning.Batch.WARM);
  }

  List<Lease> lab(List<SandboxRequest> roles, boolean dryRun) throws Exception {
    return new SandboxProvisioning(this, profile, connection)
        .provision(roles, dryRun, null, SandboxProvisioning.Batch.LAB);
  }

  Lease reset(String id) throws Exception {
    libvirt();
    var old = find(id).lease();
    old.requireAssigned();
    remaining(old);
    var spec =
        profile.resolve(
            old.os(), old.cpu(), old.ram(), old.disk(), (old.expires() - old.created()) + "s");
    var request = new SandboxRequest(old.os(), spec, 1, old.name());
    return new SandboxProvisioning(this, profile, connection)
        .provision(
            List.of(request),
            false,
            old,
            old.session().startsWith("lab-")
                ? SandboxProvisioning.Batch.LAB
                : SandboxProvisioning.Batch.NORMAL)
        .get(0);
  }

  void ready(Lease l) throws Exception {
    guest(l).awaitReady(remaining(l));
  }

  Duration remaining(Lease l) {
    return l.bounded(timeout, Instant.now());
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
