package com.mnemosyne.app.sandbox;

import static com.mnemosyne.app.sandbox.SandboxCli.print;
import static com.mnemosyne.app.sandbox.SandboxCli.view;

import java.util.List;
import java.util.Map;
import picocli.CommandLine.*;

final class SandboxLifecycleCommands {
  private SandboxLifecycleCommands() {}

  @Command(name = "down", description = "Delete the guests in one lab session.")
  static final class Down extends SandboxCli.Subcommand {
    @Option(names = "--session", paramLabel = "SESSION", required = true)
    String session;

    @Option(names = "--dry-run", description = "Preview only.")
    boolean dry;

    @Override
    public Integer call() throws Exception {
      return destroy(cli, List.of(), session, dry);
    }
  }

  @Command(name = "destroy", description = "Delete guests by ID or by session.")
  static final class Destroy extends SandboxCli.Subcommand {
    @Parameters(
        arity = "0..*",
        paramLabel = "ID",
        description = "One or more sandbox IDs instead of --session.")
    List<String> ids;

    @Option(
        names = "--session",
        paramLabel = "SESSION",
        description = "Delete this profile's guests in the session instead of passing IDs.")
    String session;

    @Option(names = "--dry-run", description = "Preview only.")
    boolean dry;

    @Override
    public Integer call() throws Exception {
      return destroy(cli, ids, session, dry);
    }
  }

  @Command(name = "gc", description = "Preview expired sandboxes. Use --apply to delete them.")
  static final class Gc extends SandboxCli.Subcommand {
    @Option(names = "--apply", description = "Delete expired sandboxes.")
    boolean apply;

    @Override
    public Integer call() throws Exception {
      try (var s = cli.service()) {
        return s.lock(() -> new SandboxCleanup(s).collect(apply));
      }
    }
  }

  @Command(name = "wait", description = "Wait for SSH, cloud-init and a matching sandbox ID.")
  static final class WaitReady extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Override
    public Integer call() throws Exception {
      try (var s = cli.service()) {
        var l = s.usable(id);
        s.ready(l);
        return print(view(l, "ready"));
      }
    }
  }

  @Command(
      name = "extend",
      description = "Add time to a running sandbox lease within limits.maxTtl.")
  static final class Extend extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Option(
        names = "--ttl",
        paramLabel = "DURATION",
        required = true,
        description = "Time to add to the current expiry, e.g. 15m.")
    String ttl;

    @Override
    public Integer call() throws Exception {
      Lease.uuid(id);
      var extra = SandboxProfile.duration(ttl);
      var p = SandboxProfile.load(cli.file);
      try (var s = cli.service(p)) {
        var lease = s.lock(() -> s.store.extend(id, extra, p.limits().maxTtl()));
        return print(view(lease, "running"));
      }
    }
  }

  @Command(name = "reset", description = "Replace a sandbox with a clean guest and a new ID.")
  static final class Reset extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Override
    public Integer call() throws Exception {
      try (var s = cli.service()) {
        var replacement = s.lock(() -> s.reset(id));
        s.ready(replacement);
        return print(view(replacement, "ready"));
      }
    }
  }

  @Command(name = "snapshot", description = "Save the running guest memory and disk.")
  static final class Snapshot extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Parameters(index = "1", paramLabel = "NAME")
    String name;

    @Override
    public Integer call() throws Exception {
      try (var s = cli.service()) {
        return s.lock(
            () -> {
              var l = s.usable(id);
              s.checkSnapshotSpace(l);
              s.libvirt().checked(l, d -> Snapshots.create(d, l, name));
              return print(Map.of("id", id, "snapshot", name, "status", "saved"));
            });
      }
    }
  }

  @Command(name = "snapshots", description = "List saved snapshots for a sandbox.")
  static final class ListSnapshots extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Override
    public Integer call() throws Exception {
      try (var s = cli.service()) {
        var l = s.find(id).lease();
        s.libvirt().checked(l, d -> print(Snapshots.list(d, l)));
        return 0;
      }
    }
  }

  @Command(
      name = "restore",
      description = "Restore a snapshot, wait for readiness and set the guest clock.")
  static final class Restore extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Parameters(index = "1", paramLabel = "NAME")
    String name;

    @Override
    public Integer call() throws Exception {
      try (var s = cli.service()) {
        return s.lock(
            () -> {
              var l = s.usable(id);
              var probe = s.guest(l).restoreProbe();
              s.libvirt().checked(l, d -> Snapshots.restore(d, l, name));
              GuestProcess.RESTORE.waitForProbe(probe, s.remaining(l));
              return print(view(l, "ready"));
            });
      }
    }
  }

  private static int destroy(SandboxCli cli, List<String> ids, String session, boolean dry)
      throws Exception {
    var targets = new SandboxCleanup.Targets(ids, session);
    try (var s = cli.service()) {
      return s.lock(() -> new SandboxCleanup(s).destroy(targets, dry));
    }
  }
}
