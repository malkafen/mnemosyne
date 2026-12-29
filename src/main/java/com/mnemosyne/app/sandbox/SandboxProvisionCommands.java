package com.mnemosyne.app.sandbox;

import static com.mnemosyne.app.sandbox.SandboxCli.print;
import static com.mnemosyne.app.sandbox.SandboxCli.view;

import com.mnemosyne.app.sandbox.SandboxCli.Creation;
import com.mnemosyne.app.sandbox.SandboxCli.Shape;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import picocli.CommandLine.*;

final class SandboxProvisionCommands {
  private SandboxProvisionCommands() {}

  @Command(name = "place", description = "Choose a fleet profile and provision one sandbox.")
  static final class Place extends SandboxCli.Subcommand {
    @Mixin Shape shape;

    @Option(
        names = "--fleet",
        paramLabel = "FILE",
        required = true,
        description = "Operator fleet YAML mapping aliases to profile files.")
    Path fleet;

    @Option(
        names = "--require-cpu",
        paramLabel = "FEATURE,...",
        description = "Require advertised host CPU features.")
    List<String> features;

    @Option(names = "--name", paramLabel = "LABEL", description = "Guest role.")
    String name;

    @Option(names = "--dry-run", description = "Check all hosts without provisioning.")
    boolean dry;

    @Override
    public Integer call() throws Exception {
      if (cli.spec.commandLine().getParseResult().hasMatchedOption("--profile"))
        throw new IllegalArgumentException("place uses --fleet, omit --profile");
      cli.deadline();
      return new SandboxPlacement(cli, shape, features, name).run(fleet, dry);
    }
  }

  @Command(name = "create", description = "Provision guests and wait for SSH and cloud-init.")
  static final class Create extends SandboxCli.Subcommand {
    @Mixin Creation shape;

    @Option(names = "--count", description = "Number of guests (default 1).", paramLabel = "N")
    Integer count;

    @Option(
        names = "--name",
        paramLabel = "LABEL",
        description = "Optional non-unique label for one guest (--count 1).")
    String name;

    @Option(
        names = "--names",
        paramLabel = "LABEL,...",
        description = "Distinct guest labels in order. Implies --count. Omit --name.")
    String names;

    @Option(names = "--dry-run", description = "Preview only.")
    boolean dry;

    @Override
    public Integer call() throws Exception {
      var p = SandboxProfile.load(cli.file);
      var recipe = shape.recipe();
      var labels = names == null ? List.<String>of() : List.of(names.split(",", -1));
      int guests = count == null ? Math.max(1, labels.size()) : count;
      var request = new SandboxService.Request(shape.os, shape.resolve(p), guests, name, labels);
      try (var s = cli.service(p)) {
        var leases = s.lock(() -> s.provision(request, dry));
        return SandboxLab.report(s, leases, dry, guests == 1, recipe);
      }
    }
  }

  @Command(name = "prepare", description = "Install a bundled Debian toolchain in a running guest.")
  static final class Prepare extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Option(
        names = "--environment",
        paramLabel = "NAME",
        required = true,
        description = "Name from capabilities.environments.")
    String name;

    @Override
    public Integer call() throws Exception {
      Lease.uuid(id);
      var recipe = SandboxEnvironment.load(name);
      try (var s = cli.service()) {
        var lease = s.usable(id);
        s.ready(lease);
        recipe.install(s, lease);
        return print(Map.of("id", id, "environment", name, "status", "ready"));
      }
    }
  }

  @Command(name = "warm", description = "Fill a pool of unused ready guests with this shape.")
  static final class Warm extends SandboxCli.Subcommand {
    @Mixin Shape shape;

    @Option(
        names = "--count",
        defaultValue = "1",
        paramLabel = "N",
        description = "Target count of idle guests.")
    int count;

    @Option(names = "--dry-run", description = "Preview the missing guests.")
    boolean dry;

    @Override
    public Integer call() throws Exception {
      var profile = SandboxProfile.load(cli.file);
      var pool = new WarmPool(profile, shape.os, shape.resolve(profile));
      if (count < 1 || count > profile.limits().maxVMs())
        throw new IllegalArgumentException("--count must be positive and within limits.maxVMs");
      try (var service = cli.service(profile)) {
        var added = service.lock(() -> pool.fill(service, count, dry));
        return print(added.stream().map(l -> view(l, dry ? "planned" : "warm")).toList());
      }
    }
  }

  @Command(
      name = "acquire",
      description = "Claim one idle guest. Explicit --ttl sets the minimum remaining lifetime.")
  static final class Acquire extends SandboxCli.Subcommand {
    @Mixin Shape shape;

    @Override
    public Integer call() throws Exception {
      var profile = SandboxProfile.load(cli.file);
      var pool = new WarmPool(profile, shape.os, shape.resolve(profile));
      try (var service = cli.service(profile)) {
        Duration minimum = shape.ttl == null ? Duration.ZERO : pool.specs().ttl();
        var lease = service.lock(() -> pool.acquire(service, minimum));
        return print(view(lease, "ready"));
      }
    }
  }
}
