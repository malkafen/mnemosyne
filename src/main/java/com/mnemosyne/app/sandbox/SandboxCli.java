package com.mnemosyne.app.sandbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import picocli.CommandLine;
import picocli.CommandLine.*;

@Command(
    name = "sandbox",
    mixinStandardHelpOptions = true,
    description = "Disposable libvirt guests. JSON by default.")
public final class SandboxCli {
  private static final ObjectMapper JSON = new ObjectMapper();

  @Option(
      names = {"-f", "--profile"},
      scope = ScopeType.INHERIT,
      description = "Sandbox YAML (MNEM_SANDBOX_FILE)")
  Path file =
      Path.of(System.getenv().getOrDefault("MNEM_SANDBOX_FILE", "/etc/mnemosyne/sandbox.yml"));

  @Option(names = "--timeout", scope = ScopeType.INHERIT)
  String timeout = "3m";

  @Option(names = "--json", scope = ScopeType.INHERIT)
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
                  || !Set.of("exec", "run").contains(parsed.subcommand().commandSpec().name())))
            throw new ParameterException(cmd, "Only exec and run accept -- COMMAND");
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

  private Duration deadline() {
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

  private SandboxService service(SandboxProfile p) throws Exception {
    var path =
        Path.of(
            System.getenv()
                .getOrDefault(
                    "MNEM_SANDBOX_STATE",
                    System.getProperty("user.home") + "/.local/state/mnemosyne"));
    return new SandboxService(p, path, deadline());
  }

  private SandboxService service() throws Exception {
    return service(SandboxProfile.load(file));
  }

  @Command(name = "capabilities")
  int capabilities() throws Exception {
    var p = SandboxProfile.load(file);
    var d = p.defaults();
    var m = p.limits();
    return print(
        Map.of(
            "apiVersion",
            1,
            "images",
            new TreeSet<>(p.images().keySet()),
            "owner",
            p.owner(),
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

  @Command(name = "list")
  int list() throws Exception {
    try (var s = service()) {
      return print(s.list().stream().map(SandboxCli::view).toList());
    }
  }

  @Command(name = "inspect")
  int inspect(@Parameters(index = "0") String id) throws Exception {
    try (var s = service()) {
      return print(view(s.find(id)));
    }
  }

  static class Shape {
    @Option(names = "--os", required = true)
    String os;

    @Option(names = "--cpu")
    Integer cpu;

    @Option(names = "--ram")
    Integer ram;

    @Option(names = "--disk")
    Integer disk;

    @Option(names = "--ttl")
    String ttl;

    SandboxProfile.Specs resolve(SandboxProfile p) {
      return p.resolve(os, cpu, ram, disk, ttl);
    }
  }

  @Command(name = "create")
  int create(
      @Mixin Shape shape,
      @Option(names = "--count", defaultValue = "1") int count,
      @Option(names = "--dry-run") boolean dry)
      throws Exception {
    var p = SandboxProfile.load(file);
    var spec = shape.resolve(p);
    try (var s = service(p)) {
      var leases = s.lock(() -> s.provision(shape.os, spec, count, dry));
      if (!dry)
        for (var l : leases) {
          try {
            s.ready(l);
          } catch (Exception failure) {
            for (var retained : leases) event("retained", retained);
            throw failure;
          }
        }
      var result = leases.stream().map(l -> view(l, dry ? "planned" : "ready")).toList();
      return print(count == 1 ? result.get(0) : result);
    }
  }

  @Command(name = "destroy")
  int destroy(@Parameters(index = "0") String id, @Option(names = "--dry-run") boolean dry)
      throws Exception {
    try (var s = service()) {
      return s.lock(
          () -> {
            var l = s.find(id).lease();
            if (!dry) s.remove(l);
            else s.store.checked(l, d -> {});
            return print(view(l, dry ? "would_destroy" : "destroyed"));
          });
    }
  }

  @Command(name = "gc")
  int gc(@Option(names = "--apply") boolean apply) throws Exception {
    try (var s = service()) {
      return s.lock(
          () -> {
            var now = Instant.now();
            var expired =
                s.list().stream()
                    .map(SandboxStore.Entry::lease)
                    .filter(l -> l.expired(now))
                    .toList();
            if (apply) {
              List<Map<String, Object>> results = new ArrayList<>();
              int status = 0;
              for (var l : expired) {
                try {
                  s.remove(l);
                  results.add(view(l, "destroyed"));
                } catch (Exception failure) {
                  var result = view(l, "cleanup_failed");
                  result.put("message", failure.getMessage());
                  results.add(result);
                  status = 1;
                }
              }
              print(results);
              return status;
            }
            return print(expired.stream().map(l -> view(l, "would_destroy")).toList());
          });
    }
  }

  @Command(name = "wait")
  int waitReady(@Parameters(index = "0") String id) throws Exception {
    try (var s = service()) {
      var l = s.usable(id);
      s.ready(l);
      return print(view(l, "ready"));
    }
  }

  private void requireCommand() {
    if (command.isEmpty() || command.get(0).isEmpty())
      throw new IllegalArgumentException("Pass -- COMMAND [ARG...]");
  }

  @Command(name = "exec")
  int exec(@Parameters(index = "0") String id) throws Exception {
    requireCommand();
    try (var s = service()) {
      var l = s.usable(id);
      return s.guest(l).exec(command, s.remaining(l));
    }
  }

  @Command(name = "copy")
  int copy(@Parameters(index = "0") String source, @Parameters(index = "1") String target)
      throws Exception {
    int colon = target.indexOf(':');
    if (colon < 1 || !target.substring(colon + 1).startsWith("/"))
      throw new IllegalArgumentException("Use ID:/absolute/guest/path");
    try (var s = service()) {
      var l = s.usable(target.substring(0, colon));
      int status = s.guest(l).copy(source, target.substring(colon + 1), s.remaining(l));
      return status == 0 ? print(Map.of("id", l.id(), "status", "copied")) : status;
    }
  }

  @Command(name = "run")
  int run(@Mixin Shape shape, @Option(names = "--keep-on-failure") boolean keep) throws Exception {
    requireCommand();
    var p = SandboxProfile.load(file);
    var spec = shape.resolve(p);
    try (var s = service(p)) {
      var l = s.lock(() -> s.provision(shape.os, spec, 1, false).get(0));
      boolean success = false;
      try {
        s.ready(l);
        event("ready", l);
        int code = s.guest(l).exec(command, s.remaining(l));
        success = code == 0;
        return code;
      } finally {
        if (success || !keep)
          s.lock(
              () -> {
                s.remove(l);
                return null;
              });
        else event("retained", l);
      }
    }
  }

  @Command(name = "reset")
  int reset(@Parameters(index = "0") String id) throws Exception {
    try (var s = service()) {
      var replacement = s.lock(() -> s.reset(id));
      s.ready(replacement);
      return print(view(replacement, "ready"));
    }
  }

  @Command(name = "snapshot")
  int snapshot(@Parameters(index = "0") String id, @Parameters(index = "1") String name)
      throws Exception {
    try (var s = service()) {
      return s.lock(
          () -> {
            var l = s.usable(id);
            s.checkSnapshotSpace(l);
            s.store.checked(l, d -> Snapshots.create(d, l, name));
            return print(Map.of("id", id, "snapshot", name, "status", "saved"));
          });
    }
  }

  @Command(name = "snapshots")
  int snapshots(@Parameters(index = "0") String id) throws Exception {
    try (var s = service()) {
      var l = s.find(id).lease();
      s.store.checked(l, d -> print(Snapshots.list(d, l)));
      return 0;
    }
  }

  @Command(name = "restore")
  int restore(@Parameters(index = "0") String id, @Parameters(index = "1") String name)
      throws Exception {
    try (var s = service()) {
      return s.lock(
          () -> {
            var l = s.usable(id);
            s.store.checked(l, d -> Snapshots.restore(d, l, name));
            s.ready(l);
            return print(view(l, "ready"));
          });
    }
  }
}
