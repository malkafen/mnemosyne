package com.mnemosyne.app.sandbox;

import com.mnemosyne.app.utils.Sha256Util;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;

/** One-use ready guests. Fill and acquisition run inside the shared allocation lock. */
record WarmPool(SandboxProfile profile, String os, SandboxProfile.Specs specs) {
  private String prefix() {
    String config =
        SandboxCli.json(
            List.of(
                profile.host(),
                profile.port(),
                profile.guestKey(),
                profile.images().get(os),
                profile.ipRange(),
                profile.dns(),
                java.util.Objects.toString(profile.gateway(), "")));
    return "warm-" + Sha256Util.sha256Hex(config) + "-";
  }

  private List<Lease> candidates(SandboxService service, Duration minimum) throws Exception {
    var now = Instant.now();
    String marker = prefix();
    return service.list().stream()
        .filter(SandboxStore.Entry::running)
        .map(SandboxStore.Entry::lease)
        .filter(l -> l.session().startsWith(marker) && l.name() == null)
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
    long idle =
        candidates(service, Duration.ZERO).stream()
            .filter(l -> l.expires() - l.created() == specs.ttl().getSeconds())
            .count();
    if (idle >= target) return List.of();
    var request = new SandboxService.Request(os, specs, target - (int) idle, null);
    var created = service.warm(request, dry);
    if (dry) return created;
    var result = new ArrayList<Lease>();
    try {
      for (var l : created) {
        if (!l.session().startsWith("warming-"))
          throw new IllegalStateException("Unexpected pool lease");
        service.ready(l);
        result.add(transition(service, l, prefix() + UUID.randomUUID(), Duration.ZERO));
      }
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
    service.store.checked(lease, d -> {});
    service.guest(lease).requirePin();
    service.ready(lease);
    return transition(service, lease, UUID.randomUUID().toString(), minimum);
  }

  private static Lease transition(
      SandboxService service, Lease previous, String session, Duration minimum) throws Exception {
    var next = previous.withSession(session);
    service.store.checked(
        previous,
        d -> {
          if (d.snapshotNum() != 0)
            throw new IllegalStateException("Unexpected snapshot on a reserved guest");
          if (previous.expired(Instant.now().plus(minimum)))
            throw new IllegalStateException("Insufficient remaining lifetime on reserved guest");
          SandboxStore.writeLease(d, previous, next);
        });
    return next;
  }
}
