package com.mnemosyne.app.sandbox;

import com.mnemosyne.app.utils.Sha256Util;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.libvirt.Domain;

/** One-use ready guests. Fill and acquisition run inside the shared allocation lock. */
record WarmPool(SandboxProfile profile, String os, SandboxProfile.Specs specs) {
  private String prefix() {
    String config =
        SandboxCli.json(
            List.of(
                profile.host(),
                profile.port(),
                profile.guestKey(),
                profile.cpuMode().value(),
                profile.images().get(os),
                profile.ipRange(),
                profile.dns(),
                java.util.Objects.toString(profile.gateway(), "")));
    return "warm-" + Sha256Util.sha256Hex(config) + "-";
  }

  private List<Lease> candidates(SandboxService service, Duration minimum) throws Exception {
    var now = Instant.now();
    var marker =
        Pattern.compile(
            prefix() + "[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    var addresses = Set.copyOf(profile.addresses());
    return service.list().stream()
        .filter(SandboxStore.Entry::running)
        .map(SandboxStore.Entry::lease)
        .filter(l -> l.name() == null && marker.matcher(l.session()).matches())
        .filter(l -> addresses.contains(l.cidr()) && l.created() <= now.getEpochSecond())
        .filter(
            l ->
                os.equals(l.os())
                    && l.cpu() == specs.cpu()
                    && l.ram() == specs.ram()
                    && l.disk() == specs.disk())
        .filter(l -> l.expires() - l.created() <= profile.limits().maxTtl().getSeconds())
        .filter(l -> !l.expired(now.plus(minimum)))
        .sorted(Comparator.comparingLong(Lease::expires).thenComparing(Lease::id))
        .toList();
  }

  List<Lease> fill(SandboxService service, int target, boolean dry) throws Exception {
    var idle =
        candidates(service, Duration.ZERO).stream()
            .filter(l -> l.expires() - l.created() == specs.ttl().getSeconds())
            .limit(target)
            .toList();
    for (var lease : idle) recheck(service, lease, dry);
    if (idle.size() == target) {
      for (var lease : idle) requireLifetime(lease, Duration.ZERO);
      return List.of();
    }
    return fillMissing(service, target - idle.size(), idle, dry);
  }

  private List<Lease> fillMissing(
      SandboxService service, int missing, List<Lease> idle, boolean dry) throws Exception {
    var request = new SandboxService.Request(os, specs, missing, null);
    var created = service.warm(request, dry);
    if (dry) return created;
    return publishCreated(service, created, idle);
  }

  private List<Lease> publishCreated(SandboxService service, List<Lease> created, List<Lease> idle)
      throws Exception {
    var result = new ArrayList<Lease>();
    try {
      for (var l : created) {
        if (!l.session().startsWith("warming-"))
          throw new IllegalStateException("Unexpected pool lease");
        service.ready(l);
        service.guest(l).requirePin();
        result.add(transition(service, l, prefix() + UUID.randomUUID(), Duration.ZERO));
      }
      for (var lease : idle) requireLifetime(lease, Duration.ZERO);
      for (var lease : result) requireLifetime(lease, Duration.ZERO);
      return result;
    } catch (Exception failure) {
      for (int i = result.size(); i < created.size(); i++)
        SandboxCli.event("retained", created.get(i));
      throw failure;
    }
  }

  Lease acquire(SandboxService service, Duration minimum) throws Exception {
    var lease =
        candidates(service, minimum).stream()
            .findFirst()
            .orElseThrow(
                () -> new IllegalStateException("No matching warm guests, run warm first"));
    recheck(service, lease, false);
    var acquired = transition(service, lease, UUID.randomUUID().toString(), minimum);
    try {
      requireLifetime(acquired, minimum);
      return acquired;
    } catch (IllegalStateException failure) {
      SandboxCli.event("retained", acquired);
      throw failure;
    }
  }

  private static void recheck(SandboxService service, Lease lease, boolean dry) throws Exception {
    service.libvirt().checked(lease, WarmPool::requireIdle);
    var probe = service.guest(lease).pinnedReadinessProbe();
    if (!dry) GuestProcess.PROBE.waitForProbe(probe, service.remaining(lease));
  }

  private static void requireIdle(Domain domain) throws Exception {
    if (domain.isActive() != 1) throw new IllegalStateException("Reserved guest stopped");
    if (domain.snapshotNum() != 0)
      throw new IllegalStateException("Unexpected snapshot on a reserved guest");
  }

  private static void requireLifetime(Lease lease, Duration minimum) {
    if (lease.expired(Instant.now().plus(minimum)))
      throw new IllegalStateException("Insufficient remaining lifetime on reserved guest");
  }

  private static Lease transition(
      SandboxService service, Lease previous, String session, Duration minimum) throws Exception {
    var next = previous.withSession(session);
    service
        .libvirt()
        .checked(
            previous,
            d -> {
              requireIdle(d);
              requireLifetime(previous, minimum);
              SandboxStore.writeLease(d, previous, next);
            });
    return next;
  }
}
