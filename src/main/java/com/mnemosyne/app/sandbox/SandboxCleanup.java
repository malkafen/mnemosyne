package com.mnemosyne.app.sandbox;

import static com.mnemosyne.app.sandbox.SandboxCli.print;
import static com.mnemosyne.app.sandbox.SandboxCli.view;

import java.time.Instant;
import java.util.*;

final class SandboxCleanup {
  private final SandboxService service;
  private final Map<String, Lease> owned = new LinkedHashMap<>();

  SandboxCleanup(SandboxService service) throws Exception {
    this.service = service;
    for (var entry : service.list()) owned.put(entry.lease().id(), entry.lease());
  }

  record Targets(List<String> ids, String session) {
    Targets {
      if (ids == null) ids = List.of();
      if (session == null ? ids.isEmpty() : !ids.isEmpty())
        throw new IllegalArgumentException("Pass one or more IDs or --session SESSION");
      if (session != null && !session.matches("[A-Za-z0-9_][A-Za-z0-9._-]{0,127}"))
        throw new IllegalArgumentException("Invalid --session identifier");
      ids.forEach(Lease::uuid);
      if (new HashSet<>(ids).size() != ids.size())
        throw new IllegalArgumentException("Pass each sandbox ID only once");
    }
  }

  int destroy(Targets targets, boolean dry) {
    var ids = targets.ids();
    var session = targets.session();
    if (session != null) {
      ids =
          owned.values().stream().filter(l -> session.equals(l.session())).map(Lease::id).toList();
    }
    return process(ids, session == null && ids.size() == 1, dry);
  }

  int collect(boolean apply) {
    var now = Instant.now();
    var expired = owned.values().stream().filter(l -> l.expired(now)).toList();
    if (!apply) return print(expired.stream().map(l -> view(l, "would_destroy")).toList());
    return process(expired.stream().map(Lease::id).toList(), false, false);
  }

  private int process(List<String> ids, boolean single, boolean dry) {
    List<Map<String, Object>> results = new ArrayList<>();
    int status = 0;
    for (String id : ids) {
      var lease = owned.get(id);
      if (lease == null) {
        results.add(
            Map.of(
                "id",
                id,
                "status",
                "cleanup_failed",
                "message",
                "Sandbox not found in this profile"));
        status = 1;
        continue;
      }
      try {
        if (dry) service.previewRemoval(lease);
        else service.remove(lease);
        results.add(view(lease, dry ? "would_destroy" : "destroyed"));
      } catch (Exception failure) {
        var result = view(lease, "cleanup_failed");
        result.put("message", failure.getMessage());
        results.add(result);
        status = 1;
      }
    }
    print(single ? results.get(0) : results);
    return status;
  }
}
