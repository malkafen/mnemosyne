package com.mnemosyne.app.sandbox;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.*;
import java.util.*;

final class MacHost implements LeaseStore {
  static final Set<String> UNSUPPORTED =
      Set.of("up", "down", "warm", "acquire", "place", "reset", "snapshot", "snapshots", "restore");

  private final SandboxProfile profile;
  private final MacTransport host;

  MacHost(SandboxProfile profile) {
    this.profile = profile;
    host = new MacTransport(profile);
  }

  static void requireSupported(String command) {
    if (UNSUPPORTED.contains(command))
      throw new IllegalArgumentException(command + " requires a libvirt profile");
  }

  List<Lease> provision(SandboxService.Request request, boolean dry) throws Exception {
    Path key = Path.of(profile.guestKey());
    if (!Files.isRegularFile(key) || !Files.isReadable(key) || Files.size(key) == 0)
      throw new IllegalArgumentException("Missing guestKey");
    var pub = Path.of(key + ".pub");
    if (!Files.isRegularFile(pub) || Files.size(pub) > 65536)
      throw new IllegalArgumentException("Provide a valid OpenSSH public key next to guestKey");
    String publicKey = Seed.validatePublicKey(Files.readString(pub));
    String session = UUID.randomUUID().toString();
    var leases = new ArrayList<Lease>();
    var guests = new ArrayList<Map<String, Object>>();
    for (int i = 0; i < request.count(); i++) {
      var lease = lease(request, session, i);
      var seed = new Seed(lease.id(), lease.cidr(), null, List.of(), publicKey);
      leases.add(lease);
      guests.add(Map.of("lease", lease, "mac", seed.mac(), "userData", seed.userData()));
    }
    if (!dry) leases.forEach(l -> SandboxCli.event("creating", l));
    host.call(
        dry ? "preview" : "create",
        Map.of("guests", guests, "image", profile.images().get(request.os())));
    return leases;
  }

  private Lease lease(SandboxService.Request request, String session, int index) {
    var specs = request.specs();
    var now = Instant.now();
    return new Lease(
        "sb-" + UUID.randomUUID().toString().replace("-", ""),
        profile.owner(),
        session,
        profile.pool(),
        profile.network(),
        request.os(),
        "10.0.2.15/24",
        specs.cpu(),
        specs.ram(),
        specs.disk(),
        now.getEpochSecond(),
        now.plus(specs.ttl()).getEpochSecond(),
        request.label(index));
  }

  String doctor() throws Exception {
    return host.call(
            "doctor",
            Map.of(
                "images",
                profile.images().values(),
                "disk",
                profile.defaults().disk(),
                "ram",
                profile.defaults().ram()))
        .asText();
  }

  @Override
  public List<SandboxStore.Entry> all() throws Exception {
    return List.of(host.read("list", Map.of(), SandboxStore.Entry[].class));
  }

  @Override
  public boolean owns(Lease l) {
    return profile.owner().equals(l.owner())
        && profile.pool().equals(l.pool())
        && profile.network().equals(l.network());
  }

  @Override
  public SandboxStore.Entry find(String id) throws Exception {
    Lease.uuid(id);
    var entry = host.read("find", id, SandboxStore.Entry.class);
    if (entry == null || !id.equals(entry.lease().id()) || !owns(entry.lease()))
      throw new IllegalArgumentException("Sandbox not found in this profile");
    return entry;
  }

  @Override
  public Lease runningGuest(String id) throws Exception {
    var entry = find(id);
    if (!entry.running() || entry.lease().expired(Instant.now()))
      throw new IllegalStateException("Sandbox expired or stopped");
    entry.lease().requireAssigned();
    return entry.lease();
  }

  @Override
  public Lease extend(String id, Duration extra, Duration maximum) throws Exception {
    var lease = runningGuest(id);
    var next = lease.extend(extra, maximum);
    host.call("extend", Map.of("lease", lease, "expires", next.expires()));
    return next;
  }

  @Override
  public void verify(Lease lease) throws Exception {
    if (!lease.equals(find(lease.id()).lease()))
      throw new IllegalStateException("Sandbox lease changed");
  }

  @Override
  public void destroy(Lease lease) throws Exception {
    if (!owns(lease)) throw new IllegalArgumentException("Sandbox is outside this profile");
    host.call("destroy", lease);
  }
}
