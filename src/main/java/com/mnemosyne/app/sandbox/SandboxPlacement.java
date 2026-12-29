package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** Performs read-only host comparisons before a single, locked provisioning attempt. */
record SandboxPlacement(
    SandboxCli cli, SandboxCli.Shape shape, List<String> features, String name) {
  SandboxPlacement {
    features =
        features == null
            ? List.of()
            : features.stream().flatMap(value -> Arrays.stream(value.split(",", -1))).toList();
    for (var flag : features)
      if (!flag.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}"))
        throw new IllegalArgumentException("--require-cpu expects comma-separated CPU features");
    if (name != null) SandboxProfile.checkName("--name", name);
  }

  private static class Fleet {
    public Map<String, String> profiles;
  }

  private record Target(String alias, SandboxProfile profile, SandboxService.Request request) {}

  private record Candidate(Target target, HostCapacity capacity, Lease preview) {
    long fit() {
      return capacity.fit(target.request().specs());
    }
  }

  private List<Target> targets(Path file, Map<String, String> invalid) throws IOException {
    var profiles = SandboxProfile.readYaml(file, Fleet.class, "fleet").profiles;
    if (profiles == null || profiles.isEmpty())
      throw new IllegalArgumentException("profiles must list at least one host");
    var targets = new ArrayList<Target>();
    var endpoints = new HashSet<String>();
    for (var pair : new TreeMap<>(profiles).entrySet()) {
      String alias = pair.getKey();
      SandboxProfile.checkName("profiles alias", alias);
      if (pair.getValue().isBlank())
        throw new IllegalArgumentException("Missing profile file for " + alias);
      var p = SandboxProfile.load(file.resolveSibling(pair.getValue()));
      if (p.macos() != null) throw new IllegalArgumentException("place requires libvirt profiles");
      if (!endpoints.add(p.host().toLowerCase(Locale.ROOT) + ":" + p.port()))
        throw new IllegalArgumentException("Duplicate hypervisor in profiles at " + alias);
      try {
        targets.add(
            new Target(alias, p, new SandboxService.Request(shape.os, shape.resolve(p), 1, name)));
      } catch (IllegalArgumentException e) {
        invalid.put(alias, e.getMessage());
      }
    }
    if (targets.isEmpty()) throw new IllegalArgumentException("No matching profile " + invalid);
    return targets;
  }

  int run(Path file, boolean dry) throws Exception {
    var chosen = select(file);
    var target = chosen.target();
    if (dry) return report(chosen, chosen.preview(), "planned");
    System.err.println(SandboxCli.json(Map.of("event", "selected", "profile", target.alias())));
    try (var service = cli.service(target.profile())) {
      var lease =
          service.lock(
              () -> {
                // Never retry a create on another host after a lost response.
                admit(service, target);
                return service.provision(target.request(), false).get(0);
              });
      try {
        service.ready(lease);
      } catch (Exception failure) {
        SandboxCli.event("retained", lease);
        throw failure;
      }
      return report(chosen, lease, "ready");
    }
  }

  private Candidate select(Path file) throws Exception {
    var rejected = new TreeMap<String, String>();
    var choices = new ArrayList<Candidate>();
    for (var target : targets(file, rejected)) {
      try {
        choices.add(probe(target));
      } catch (InterruptedException interrupted) {
        throw interrupted;
      } catch (Exception failure) {
        String reason =
            failure instanceof IllegalStateException || failure instanceof IllegalArgumentException
                ? failure.getMessage()
                : failure.getClass().getSimpleName();
        rejected.put(target.alias(), reason);
      }
    }
    return choices.stream()
        .max(
            Comparator.comparingLong(Candidate::fit)
                .thenComparingLong(c -> c.capacity().ramMiB())
                .thenComparing(c -> c.target().alias(), Comparator.reverseOrder()))
        .orElseThrow(() -> new IllegalStateException("No eligible hypervisor " + rejected));
  }

  private Candidate probe(Target target) throws Exception {
    try (var s = cli.service(target.profile())) {
      return s.lock(
          () -> {
            var capacity = admit(s, target);
            var preview = s.provision(target.request(), true).get(0);
            return new Candidate(target, capacity, preview);
          });
    }
  }

  private HostCapacity admit(SandboxService service, Target target) throws Exception {
    var capacity = HostCapacity.read(service.libvirt(), target.profile(), features);
    if (capacity.fit(target.request().specs()) < 1)
      throw new IllegalStateException("Insufficient CPU, RAM or storage");
    return capacity;
  }

  private static int report(Candidate choice, Lease lease, String status) {
    var details = SandboxCli.view(lease, status);
    details.put("profile", choice.target().alias());
    details.put("capacityAtSelection", choice.capacity());
    return SandboxCli.print(details);
  }
}
