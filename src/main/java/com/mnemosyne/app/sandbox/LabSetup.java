package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

record LabSetup(String role, List<String> dependsOn, List<String> commands, String healthcheck) {
  LabSetup {
    dependsOn = List.copyOf(dependsOn);
    commands = List.copyOf(commands);
    if (new HashSet<>(dependsOn).size() != dependsOn.size())
      throw new IllegalArgumentException("dependsOn must list distinct roles");
    for (String script : commands) checkScript("setup", script);
    if (healthcheck != null) checkScript("healthcheck", healthcheck);
  }

  private static void checkScript(String field, String script) {
    if (script.isBlank() || script.indexOf('\0') >= 0)
      throw new IllegalArgumentException(field + " requires nonempty commands without NUL");
  }

  private boolean needsSetup() {
    return !dependsOn.isEmpty() || !commands.isEmpty() || healthcheck != null;
  }

  static List<LabSetup> order(Map<String, LabSetup> roles) {
    if (roles.values().stream().noneMatch(LabSetup::needsSetup)) return List.of();
    var waiting = new HashMap<String, Integer>();
    var downstream = new HashMap<String, List<String>>();
    var ready = new ArrayDeque<String>();
    for (var step : roles.values()) {
      waiting.put(step.role(), step.dependsOn().size());
      if (step.dependsOn().isEmpty()) ready.add(step.role());
      for (String dependency : step.dependsOn()) {
        if (!roles.containsKey(dependency))
          throw new IllegalArgumentException(
              "sandboxes." + step.role() + ".dependsOn must reference existing roles");
        downstream.computeIfAbsent(dependency, k -> new ArrayList<>()).add(step.role());
      }
    }
    var ordered = new ArrayList<LabSetup>();
    while (!ready.isEmpty()) {
      var name = ready.remove();
      ordered.add(roles.get(name));
      for (var child : downstream.getOrDefault(name, List.of()))
        if (waiting.merge(child, -1, Integer::sum) == 0) ready.add(child);
    }
    if (ordered.size() < roles.size())
      throw new IllegalArgumentException("Remove cycles in sandboxes dependsOn");
    return ordered;
  }

  static int preview(List<Lease> leases, List<LabSetup> order) {
    var plans = new LinkedHashMap<String, Map<String, Object>>();
    for (var lease : leases) plans.put(lease.name(), SandboxCli.view(lease, "planned"));
    int position = 0;
    for (var step : order) {
      var entry = plans.get(step.role());
      entry.put("setupOrder", ++position);
      entry.put("dependsOn", step.dependsOn());
      entry.put("setupSteps", step.commands().size());
      entry.put("healthcheck", step.healthcheck() != null);
    }
    return SandboxCli.print(plans.values());
  }

  static int run(SandboxService service, List<Lease> leases, List<LabSetup> order)
      throws Exception {
    var byRole = new HashMap<String, Lease>();
    for (var lease : leases) byRole.put(lease.name(), lease);
    try {
      for (var step : order) {
        var lease = byRole.get(step.role());
        service.ready(lease);
        for (var dependency : step.dependsOn()) service.sessionGuest(byRole.get(dependency));
        step.configure(service, lease);
      }
      for (var lease : leases) service.sessionGuest(lease);
    } catch (Exception failure) {
      for (var retained : leases) SandboxCli.event("retained", retained);
      throw failure;
    }
    return SandboxCli.print(leases.stream().map(l -> SandboxCli.view(l, "ready")).toList());
  }

  private void configure(SandboxService service, Lease lease) throws Exception {
    long deadline = System.nanoTime() + service.remaining(lease).toNanos();
    String operation = "setup";
    try {
      for (int i = 0; i < commands.size(); i++) {
        operation = "setup step " + (i + 1);
        int status = execute(service, lease, commands.get(i), deadline);
        if (status != 0)
          throw new IOException(role + " " + operation + " failed (exit " + status + ")");
      }
      if (healthcheck == null) return;
      operation = "healthcheck";
      while (true) {
        int status = execute(service, lease, healthcheck, deadline);
        if (status == 0) return;
        if (status == 125 || status == 255)
          throw new IOException(role + " healthcheck failed (exit " + status + ")");
        TimeUnit.NANOSECONDS.sleep(Math.min(500_000_000L, deadline - System.nanoTime()));
      }
    } catch (TimeoutException e) {
      throw new TimeoutException(role + " " + operation + " timed out");
    }
  }

  private static int execute(SandboxService service, Lease lease, String command, long deadline)
      throws Exception {
    if (deadline - System.nanoTime() <= 0) throw new TimeoutException();
    var guest = service.sessionGuest(lease);
    var argv = guest.pinnedCommand(List.of("sh", "-c", command));
    return GuestProcess.PROBE.run(argv, Duration.ofNanos(deadline - System.nanoTime()));
  }
}
