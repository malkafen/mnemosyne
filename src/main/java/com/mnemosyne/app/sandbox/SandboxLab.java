package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.*;

@Command(name = "up", description = "Create a new session from a sandbox lab file.")
final class SandboxLab implements Callable<Integer> {
  @ParentCommand SandboxCli cli;

  @Option(
      names = "--file",
      paramLabel = "LAB",
      required = true,
      description = "YAML roles with optional dependsOn, setup and healthcheck.")
  Path file;

  @Option(names = "--dry-run", description = "Preview only.")
  boolean dry;

  @Override
  public Integer call() throws Exception {
    var profile = SandboxProfile.load(cli.file);
    var plan = plan(file, profile);
    try (var service = cli.service(profile)) {
      var leases = service.lock(() -> service.lab(plan.requests(), dry));
      if (plan.setup().isEmpty()) return report(service, leases, dry, false, null);
      if (dry) return LabSetup.preview(leases, plan.setup());
      return LabSetup.run(service, leases, plan.setup());
    }
  }

  static int report(
      SandboxService s, List<Lease> leases, boolean dry, boolean single, SandboxEnvironment recipe)
      throws Exception {
    if (!dry) prepareGuests(s, leases, recipe);
    var result = leases.stream().map(l -> SandboxCli.view(l, dry ? "planned" : "ready")).toList();
    if (recipe != null) result.forEach(info -> info.put("environment", recipe.name()));
    return SandboxCli.print(single ? result.get(0) : result);
  }

  private static void prepareGuests(SandboxService s, List<Lease> leases, SandboxEnvironment recipe)
      throws Exception {
    try {
      for (var l : leases) {
        s.ready(l);
        if (recipe != null) recipe.install(s, l);
      }
    } catch (Exception failure) {
      for (var retained : leases) SandboxCli.event("retained", retained);
      throw failure;
    }
  }

  private static class Definition {
    public Map<String, Role> sandboxes;
  }

  private static class Role {
    public String os, ttl;
    public Integer cpu, ram, disk;
    public List<String> dependsOn = List.of(), setup = List.of();
    public String healthcheck;
  }

  static void configure(CommandLine cli, String name) {
    // After the command, -f selects the definition. Keep --profile bound to the operator profile.
    var spec = cli.getSubcommands().get(name).getCommandSpec();
    var profile = spec.findOption("--profile");
    var file = spec.findOption("--file");
    spec.remove(profile).remove(file);
    spec.addOption(file.toBuilder().names("-f", "--file").build());
    spec.addOption(profile.toBuilder().names("--profile").build());
  }

  static List<SandboxService.Request> load(Path file, SandboxProfile profile) throws IOException {
    return plan(file, profile).requests();
  }

  private record Plan(List<SandboxService.Request> requests, List<LabSetup> setup) {}

  private static Plan plan(Path file, SandboxProfile profile) throws IOException {
    var roles = SandboxProfile.readYaml(file, Definition.class, "lab").sandboxes;
    if (roles == null || roles.isEmpty())
      throw new IllegalArgumentException("sandboxes must contain at least one role");
    if (roles.size() > profile.limits().maxVMs())
      throw new IllegalArgumentException("Too many sandboxes for limits.maxVMs");
    var unique = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
    var requests = new ArrayList<SandboxService.Request>();
    var setup = new LinkedHashMap<String, LabSetup>();
    for (var entry : roles.entrySet()) {
      String name = entry.getKey();
      if (!name.matches("[a-zA-Z](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
          || "localhost".equalsIgnoreCase(name)
          || !unique.add(name))
        throw new IllegalArgumentException("Use unique host labels in sandboxes: " + name);
      var role = entry.getValue();
      try {
        var specs = profile.resolve(role.os, role.cpu, role.ram, role.disk, role.ttl);
        requests.add(new SandboxService.Request(role.os, specs, 1, name));
        setup.put(name, new LabSetup(name, role.dependsOn, role.setup, role.healthcheck));
      } catch (IllegalArgumentException e) {
        throw new IllegalArgumentException(
            "sandboxes." + name + "." + e.getMessage().replace("--", ""));
      }
    }
    return new Plan(requests, LabSetup.order(setup));
  }

  static String resolve(List<SandboxStore.Entry> entries, String name) {
    var ids =
        entries.stream()
            .map(SandboxStore.Entry::lease)
            .filter(l -> name.equals(l.name()))
            .map(Lease::id)
            .toList();
    if (ids.size() != 1)
      throw new IllegalArgumentException("--name must match one guest in this profile, or use ID");
    return ids.get(0);
  }
}
