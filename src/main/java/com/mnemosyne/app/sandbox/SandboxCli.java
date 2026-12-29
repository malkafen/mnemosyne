package com.mnemosyne.app.sandbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.config.Config;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import java.util.concurrent.Callable;
import picocli.CommandLine;
import picocli.CommandLine.*;

@Command(
    name = "sandbox",
    subcommands = {
      SandboxLab.class,
      SandboxTask.class,
      SandboxProvisionCommands.Acquire.class,
      SandboxExecutionCommands.Agent.class,
      SandboxInfoCommands.Capabilities.class,
      SandboxTransferCommands.Copy.class,
      SandboxProvisionCommands.Create.class,
      SandboxLifecycleCommands.Destroy.class,
      SandboxInfoCommands.Doctor.class,
      SandboxLifecycleCommands.Down.class,
      SandboxExecutionCommands.Exec.class,
      SandboxLifecycleCommands.Extend.class,
      SandboxExecutionCommands.Forward.class,
      SandboxLifecycleCommands.Gc.class,
      SandboxInfoCommands.Inspect.class,
      SandboxExecutionCommands.JobLogs.class,
      SandboxExecutionCommands.JobResult.class,
      SandboxExecutionCommands.JobStart.class,
      SandboxExecutionCommands.JobStatus.class,
      SandboxInfoCommands.ListGuests.class,
      SandboxInfoCommands.Mcp.class,
      SandboxTransferCommands.Patch.class,
      SandboxProvisionCommands.Place.class,
      SandboxProvisionCommands.Prepare.class,
      SandboxTransferCommands.Pull.class,
      SandboxLifecycleCommands.Reset.class,
      SandboxLifecycleCommands.Restore.class,
      SandboxExecutionCommands.Run.class,
      SandboxLifecycleCommands.Snapshot.class,
      SandboxLifecycleCommands.ListSnapshots.class,
      SandboxTransferCommands.Sync.class,
      SandboxLifecycleCommands.WaitReady.class,
      SandboxProvisionCommands.Warm.class
    },
    versionProvider = Config.PomVersionProvider.class,
    description = "Disposable libvirt guests. JSON by default.")
public final class SandboxCli {
  private static final ObjectMapper JSON = new ObjectMapper();

  static final String COMMAND_HELP =
      "Append "
          + SandboxCommandCatalog.TAIL
          + ". Arguments after -- are literal, including @file and --help. Single-guest commands stream guest output and return its exit code.";

  @Spec CommandLine.Model.CommandSpec spec;

  @Option(
      names = {"-h", "--help"},
      usageHelp = true,
      scope = ScopeType.INHERIT,
      description = "Show this help and exit.")
  boolean help;

  @Option(
      names = {"-V", "--version"},
      versionHelp = true,
      description = "Show version and exit.")
  boolean version;

  @Option(
      names = {"-f", "--profile"},
      paramLabel = "FILE",
      scope = ScopeType.INHERIT,
      description = "Sandbox YAML (MNEM_SANDBOX_FILE)")
  Path file =
      Path.of(System.getenv().getOrDefault("MNEM_SANDBOX_FILE", "/etc/mnemosyne/sandbox.yml"));

  @Option(
      names = "--timeout",
      scope = ScopeType.INHERIT,
      paramLabel = "DURATION",
      description = "Guest operation timeout (default 3m, maximum 7d).")
  String timeout = "3m";

  @Option(
      names = "--json",
      scope = ScopeType.INHERIT,
      description = "JSON by default. See capabilities for streaming and MCP commands.")
  boolean json;

  private List<String> command = List.of();

  /** Runs the sandbox CLI without consulting the ordinary inventory. */
  public static int execute(String... args) {
    var cli = new SandboxCli();
    int split = Arrays.asList(args).indexOf("--");
    if (split >= 0) {
      cli.command = List.of(Arrays.copyOfRange(args, split + 1, args.length));
      args = Arrays.copyOf(args, split);
    }
    var cmd = new CommandLine(cli).setExpandAtFiles(false);
    SandboxLab.configure(cmd, "up");
    SandboxLab.configure(cmd, "task");
    var placement = cmd.getSubcommands().get("place").getCommandSpec();
    placement.remove(placement.findOption("--profile"));
    cmd.setParameterExceptionHandler((ex, a) -> error("usage", ex, 2));
    cmd.setExecutionExceptionHandler(
        (ex, c, r) ->
            error(
                ex instanceof IllegalArgumentException ? "invalid_request" : "failed",
                ex,
                ex instanceof IllegalArgumentException ? 2 : 1));
    cmd.setExecutionStrategy(
        parsed -> {
          if (!parsed.hasSubcommand()
              && !parsed.isUsageHelpRequested()
              && !parsed.isVersionHelpRequested())
            throw new ParameterException(cmd, "Specify a sandbox command");
          if (split >= 0
              && (!parsed.hasSubcommand()
                  || !SandboxCommandCatalog.WITH_COMMAND.contains(
                      parsed.subcommand().commandSpec().name())))
            throw new ParameterException(cmd, "Only exec, run and job-start accept -- COMMAND");
          return new RunLast().execute(parsed);
        });
    return cmd.execute(args);
  }

  private static int error(String code, Exception ex, int status) {
    System.err.println(
        json(
            Map.of(
                "error",
                code,
                "message",
                Objects.toString(ex.getMessage(), ex.getClass().getSimpleName()))));
    return status;
  }

  static String json(Object o) {
    try {
      return JSON.writeValueAsString(o);
    } catch (Exception ex) {
      throw new IllegalStateException("Cannot encode response", ex);
    }
  }

  static void event(String name, Lease l) {
    System.err.println(json(Map.of("event", name, "id", l.id(), "session", l.session())));
  }

  static int print(Object o) {
    System.out.println(json(o));
    return 0;
  }

  static Map<String, Object> view(Lease l, String status) {
    var info = new LinkedHashMap<String, Object>();
    info.put("id", l.id());
    if (l.name() != null) info.put("name", l.name());
    if ("running".equals(status) && l.reserved())
      status = l.session().startsWith("warming-") ? "warming" : "warm";
    info.put("status", status);
    info.put("session", l.session());
    info.put("owner", l.owner());
    info.put("os", l.os());
    info.put("ip", l.ip());
    info.put("user", "admin");
    info.put("cpu", l.cpu());
    info.put("ram", l.ram());
    info.put("disk", l.disk());
    info.put("createdAt", Instant.ofEpochSecond(l.created()).toString());
    info.put("expiresAt", Instant.ofEpochSecond(l.expires()).toString());
    return info;
  }

  static Map<String, Object> view(SandboxStore.Entry e) {
    return view(
        e.lease(),
        e.lease().expired(Instant.now()) ? "expired" : e.running() ? "running" : "stopped");
  }

  Duration deadline() {
    Duration t;
    try {
      t = SandboxProfile.duration(timeout);
    } catch (IllegalArgumentException bad) {
      throw new IllegalArgumentException("--timeout expects a duration such as 3m");
    }
    if (t.compareTo(Duration.ofDays(7)) > 0)
      throw new IllegalArgumentException("--timeout must be at most 7d");
    return t;
  }

  SandboxService service(SandboxProfile p) throws Exception {
    if (p.macos() != null && spec != null) {
      var parsed = spec.commandLine().getParseResult();
      if (parsed != null && parsed.hasSubcommand())
        MacHost.requireSupported(parsed.subcommand().commandSpec().name());
    }
    var path =
        Path.of(
            System.getenv()
                .getOrDefault(
                    "MNEM_SANDBOX_STATE",
                    System.getProperty("user.home") + "/.local/state/mnemosyne"));
    return new SandboxService(p, path, deadline());
  }

  SandboxService service() throws Exception {
    return service(SandboxProfile.load(file));
  }

  List<String> requireCommand() {
    if (command.isEmpty() || command.get(0).isEmpty())
      throw new IllegalArgumentException("Pass -- COMMAND [ARG...]");
    return command;
  }

  abstract static class Subcommand implements Callable<Integer> {
    @ParentCommand SandboxCli cli;
  }

  static class Shape {
    @Option(
        names = "--os",
        description = "Image alias from capabilities.",
        paramLabel = "ALIAS",
        required = true)
    String os;

    @Option(names = "--cpu", description = "Virtual CPUs.", paramLabel = "N")
    Integer cpu;

    @Option(names = "--ram", description = "Memory in MiB.", paramLabel = "MiB")
    Integer ram;

    @Option(names = "--disk", description = "Root disk capacity in GiB.", paramLabel = "GiB")
    Integer disk;

    @Option(
        names = "--ttl",
        description = "Lease duration, e.g. 30m or 2h.",
        paramLabel = "DURATION")
    String ttl;

    SandboxProfile.Specs resolve(SandboxProfile p) {
      return p.resolve(os, cpu, ram, disk, ttl);
    }
  }

  static final class Creation extends Shape {
    @Option(
        names = "--environment",
        paramLabel = "NAME",
        description = "Install a bundled toolchain in the guest after boot.")
    String environment;

    SandboxEnvironment recipe() throws Exception {
      return environment == null ? null : SandboxEnvironment.load(environment);
    }
  }
}
