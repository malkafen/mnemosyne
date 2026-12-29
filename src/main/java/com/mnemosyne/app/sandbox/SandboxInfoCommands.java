package com.mnemosyne.app.sandbox;

import static com.mnemosyne.app.sandbox.SandboxCli.print;
import static com.mnemosyne.app.sandbox.SandboxCli.view;

import java.util.Map;
import java.util.TreeSet;
import picocli.CommandLine.*;

final class SandboxInfoCommands {
  private SandboxInfoCommands() {}

  @Command(
      name = "capabilities",
      description = "Show commands, image aliases and profile limits without connecting.")
  static final class Capabilities extends SandboxCli.Subcommand {
    @Override
    public Integer call() throws Exception {
      cli.deadline();
      var p = SandboxProfile.load(cli.file);
      var d = p.defaults();
      var m = p.limits();
      var catalog = SandboxCommandCatalog.commands(cli.spec);
      if (p.macos() != null) catalog.keySet().removeAll(MacHost.UNSUPPORTED);
      return print(
          Map.of(
              "apiVersion",
              1,
              "commands",
              catalog,
              "images",
              new TreeSet<>(p.images().keySet()),
              "owner",
              p.owner(),
              p.macos() == null ? "cpuMode" : "macos",
              p.macos() == null
                  ? p.cpuMode()
                  : Map.of(
                      "architecture",
                      p.macos().architecture(),
                      "acceleration",
                      p.macos().acceleration()),
              "defaults",
              Map.of(
                  "cpu",
                  d.cpu(),
                  "ram",
                  d.ram(),
                  "disk",
                  d.disk(),
                  "ttlSeconds",
                  d.ttl().toSeconds()),
              "environments",
              SandboxEnvironment.NAMES,
              "limits",
              Map.of(
                  "maxVMs",
                  m.maxVMs(),
                  "maxCpu",
                  m.maxCpu(),
                  "maxRam",
                  m.maxRam(),
                  "maxDisk",
                  m.maxDisk(),
                  "maxTtlSeconds",
                  m.maxTtl().toSeconds())));
    }
  }

  @Command(name = "mcp", description = "Serve sandbox tools over MCP on stdin and stdout.")
  static final class Mcp extends SandboxCli.Subcommand {
    @Override
    public Integer call() throws Exception {
      cli.deadline();
      var tools = new SandboxTools(cli, SandboxProfile.load(cli.file));
      var protocol = System.out;
      try {
        // Reserve stdout for JSON-RPC even with debug logging enabled.
        System.setOut(System.err);
        new McpServer(tools).serve(System.in, protocol);
        return 0;
      } finally {
        System.setOut(protocol);
      }
    }
  }

  @Command(name = "list", description = "List sandboxes owned by this profile.")
  static final class ListGuests extends SandboxCli.Subcommand {
    @Override
    public Integer call() throws Exception {
      try (var s = cli.service()) {
        return print(s.list().stream().map(SandboxCli::view).toList());
      }
    }
  }

  @Command(name = "doctor", description = "Check the runner, hypervisor and optional guest.")
  static final class Doctor extends SandboxCli.Subcommand {
    @Parameters(index = "0", arity = "0..1", paramLabel = "ID")
    String id;

    @Option(
        names = "--dns-name",
        paramLabel = "NAME",
        description = "Check IPv4 name resolution from the guest. Requires ID.")
    String dnsName;

    @Override
    public Integer call() throws Exception {
      cli.deadline();
      return new SandboxDoctor(System.getenv().getOrDefault("PATH", "")).run(cli, id, dnsName);
    }
  }

  @Command(name = "inspect", description = "Show a sandbox and its expiry.")
  static final class Inspect extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Override
    public Integer call() throws Exception {
      try (var s = cli.service()) {
        return print(view(s.find(id)));
      }
    }
  }
}
