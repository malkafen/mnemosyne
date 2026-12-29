package com.mnemosyne.app.sandbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.config.Config;
import java.nio.file.Path;
import java.time.*;
import java.util.*;
import picocli.CommandLine;
import picocli.CommandLine.*;

@Command(
    name = "sandbox",
    subcommands = {SandboxLab.class, SandboxTask.class},
    versionProvider = Config.PomVersionProvider.class,
    description = "Disposable libvirt guests. JSON by default.")
public final class SandboxCli {
  private static final ObjectMapper JSON = new ObjectMapper();

  private static final Set<String> STREAM = Set.of("exec", "run");
  private static final Set<String> WITH_COMMAND = Set.of("run", "exec", "job-start");
  private static final String TAIL = "-- COMMAND [ARG...]";
  private static final String COMMAND_HELP =
      "Append "
          + TAIL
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
                  || !WITH_COMMAND.contains(parsed.subcommand().commandSpec().name())))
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

  private SandboxService service() throws Exception {
    return service(SandboxProfile.load(file));
  }

  private Map<String, Object> commands() {
    var result = new TreeMap<String, Object>();
    spec.subcommands()
        .forEach(
            (name, sub) -> {
              var c = sub.getCommandSpec();
              var details = new LinkedHashMap<String, Object>();
              details.put("description", String.join(" ", c.usageMessage().description()));
              details.put(
                  "output", STREAM.contains(name) || name.equals("agent") ? "stream" : "json");
              if (name.equals("agent")) details.put("stdin", "prompt");
              details.put(
                  "parameters",
                  c.positionalParameters().stream()
                      .map(
                          a ->
                              Map.of(
                                  "label",
                                  a.paramLabel(),
                                  "required",
                                  a.required(),
                                  "arity",
                                  a.arity().toString()))
                      .toList());
              details.put(
                  "options",
                  c.options().stream()
                      .filter(o -> !o.usageHelp() && !o.versionHelp())
                      .map(
                          o ->
                              Map.of(
                                  "names",
                                  o.names(),
                                  "required",
                                  o.required(),
                                  "value",
                                  o.arity().max() == 0 ? "" : o.paramLabel(),
                                  "description",
                                  String.join(" ", o.description())))
                      .toList());
              if (WITH_COMMAND.contains(name)) details.put("requiredTail", TAIL);
              if (name.equals("mcp")) details.put("output", "json-rpc");
              if (name.equals("task")) {
                details.put("output", "stream");
                details.put("outputByOption", Map.of("--dry-run", "json"));
              }
              if (name.equals("exec")) {
                details.put("outputByOption", Map.of("--session", "json"));
                details.put("exactlyOneOf", List.of("ID", "--name", "--session"));
              }
              if (name.equals("destroy")) details.put("exactlyOneOf", List.of("ID", "--session"));
              result.put(name, details);
            });
    return result;
  }

  @Command(
      name = "capabilities",
      description = "Show commands, image aliases and profile limits without connecting.")
  int capabilities() throws Exception {
    deadline();
    var p = SandboxProfile.load(file);
    var d = p.defaults();
    var m = p.limits();
    var catalog = commands();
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

  @Command(name = "mcp", description = "Serve sandbox tools over MCP on stdin and stdout.")
  int mcp() throws Exception {
    deadline();
    var tools = new SandboxTools(this, SandboxProfile.load(file));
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

  @Command(name = "list", description = "List sandboxes owned by this profile.")
  int list() throws Exception {
    try (var s = service()) {
      return print(s.list().stream().map(SandboxCli::view).toList());
    }
  }

  @Command(name = "doctor", description = "Check the runner, hypervisor and optional guest.")
  int doctor(
      @Parameters(index = "0", arity = "0..1", paramLabel = "ID") String id,
      @Option(
              names = "--dns-name",
              paramLabel = "NAME",
              description = "Check IPv4 name resolution from the guest. Requires ID.")
          String dnsName)
      throws Exception {
    deadline();
    return new SandboxDoctor(System.getenv().getOrDefault("PATH", "")).run(this, id, dnsName);
  }

  @Command(name = "place", description = "Choose a fleet profile and provision one sandbox.")
  int place(
      @Mixin Shape shape,
      @Option(
              names = "--fleet",
              paramLabel = "FILE",
              required = true,
              description = "Operator fleet YAML mapping aliases to profile files.")
          Path fleet,
      @Option(
              names = "--require-cpu",
              paramLabel = "FEATURE,...",
              description = "Require advertised host CPU features.")
          List<String> features,
      @Option(names = "--name", paramLabel = "LABEL", description = "Guest role.") String name,
      @Option(names = "--dry-run", description = "Check all hosts without provisioning.")
          boolean dry)
      throws Exception {
    if (spec.commandLine().getParseResult().hasMatchedOption("--profile"))
      throw new IllegalArgumentException("place uses --fleet, omit --profile");
    deadline();
    return new SandboxPlacement(this, shape, features, name).run(fleet, dry);
  }

  @Command(name = "inspect", description = "Show a sandbox and its expiry.")
  int inspect(@Parameters(index = "0", paramLabel = "ID") String id) throws Exception {
    try (var s = service()) {
      return print(view(s.find(id)));
    }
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

  @Command(name = "create", description = "Provision guests and wait for SSH and cloud-init.")
  int create(
      @Mixin Creation shape,
      @Option(names = "--count", description = "Number of guests (default 1).", paramLabel = "N")
          Integer count,
      @Option(
              names = "--name",
              paramLabel = "LABEL",
              description = "Optional non-unique label for one guest (--count 1).")
          String name,
      @Option(
              names = "--names",
              paramLabel = "LABEL,...",
              description = "Distinct guest labels in order. Implies --count. Omit --name.")
          String names,
      @Option(names = "--dry-run", description = "Preview only.") boolean dry)
      throws Exception {
    var p = SandboxProfile.load(file);
    var recipe = shape.recipe();
    var labels = names == null ? List.<String>of() : List.of(names.split(",", -1));
    if (count == null) count = labels.isEmpty() ? 1 : labels.size();
    var request = new SandboxService.Request(shape.os, shape.resolve(p), count, name, labels);
    try (var s = service(p)) {
      var leases = s.lock(() -> s.provision(request, dry));
      return SandboxLab.report(s, leases, dry, count == 1, recipe);
    }
  }

  @Command(name = "prepare", description = "Install a bundled Debian toolchain in a running guest.")
  int prepare(
      @Parameters(index = "0", paramLabel = "ID") String id,
      @Option(
              names = "--environment",
              paramLabel = "NAME",
              required = true,
              description = "Name from capabilities.environments.")
          String name)
      throws Exception {
    Lease.uuid(id);
    var recipe = SandboxEnvironment.load(name);
    try (var s = service()) {
      var lease = s.usable(id);
      s.ready(lease);
      recipe.install(s, lease);
      return print(Map.of("id", id, "environment", name, "status", "ready"));
    }
  }

  @Command(name = "down", description = "Delete the guests in one lab session.")
  int down(
      @Option(names = "--session", paramLabel = "SESSION", required = true) String session,
      @Option(names = "--dry-run", description = "Preview only.") boolean dry)
      throws Exception {
    return destroy(List.of(), session, dry);
  }

  @Command(name = "destroy", description = "Delete guests by ID or by session.")
  int destroy(
      @Parameters(
              arity = "0..*",
              paramLabel = "ID",
              description = "One or more sandbox IDs instead of --session.")
          List<String> ids,
      @Option(
              names = "--session",
              paramLabel = "SESSION",
              description = "Delete this profile's guests in the session instead of passing IDs.")
          String session,
      @Option(names = "--dry-run", description = "Preview only.") boolean dry)
      throws Exception {
    var targets = new SandboxCleanup.Targets(ids, session);
    try (var s = service()) {
      return s.lock(() -> new SandboxCleanup(s).destroy(targets, dry));
    }
  }

  @Command(name = "warm", description = "Fill a pool of unused ready guests with this shape.")
  int warm(
      @Mixin Shape shape,
      @Option(
              names = "--count",
              defaultValue = "1",
              paramLabel = "N",
              description = "Target count of idle guests.")
          int count,
      @Option(names = "--dry-run", description = "Preview the missing guests.") boolean dry)
      throws Exception {
    var profile = SandboxProfile.load(file);
    var pool = new WarmPool(profile, shape.os, shape.resolve(profile));
    if (count < 1 || count > profile.limits().maxVMs())
      throw new IllegalArgumentException("--count must be positive and within limits.maxVMs");
    try (var service = service(profile)) {
      var added = service.lock(() -> pool.fill(service, count, dry));
      return print(added.stream().map(l -> view(l, dry ? "planned" : "warm")).toList());
    }
  }

  @Command(
      name = "acquire",
      description = "Claim one idle guest. Explicit --ttl sets the minimum remaining lifetime.")
  int acquire(@Mixin Shape shape) throws Exception {
    var profile = SandboxProfile.load(file);
    var pool = new WarmPool(profile, shape.os, shape.resolve(profile));
    try (var service = service(profile)) {
      Duration minimum = shape.ttl == null ? Duration.ZERO : pool.specs().ttl();
      var lease = service.lock(() -> pool.acquire(service, minimum));
      return print(view(lease, "ready"));
    }
  }

  @Command(name = "gc", description = "Preview expired sandboxes. Use --apply to delete them.")
  int gc(@Option(names = "--apply", description = "Delete expired sandboxes.") boolean apply)
      throws Exception {
    try (var s = service()) {
      return s.lock(() -> new SandboxCleanup(s).collect(apply));
    }
  }

  @Command(name = "wait", description = "Wait for SSH, cloud-init and a matching sandbox ID.")
  int waitReady(@Parameters(index = "0", paramLabel = "ID") String id) throws Exception {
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

  @Command(
      name = "exec",
      description = "Run a command on one guest or a session.",
      footer = COMMAND_HELP)
  int exec(
      @Parameters(index = "0", arity = "0..1", paramLabel = "ID") String id,
      @Option(
              names = "--name",
              paramLabel = "LABEL",
              description = "Select one guest by unique role instead of ID.")
          String name,
      @Option(
              names = "--session",
              paramLabel = "SESSION",
              description =
                  "Run in parallel on this profile's session instead of ID. No stdin. Returns a JSON array with exit codes and bounded output.")
          String session)
      throws Exception {
    requireCommand();
    if ((id == null ? 0 : 1) + (name == null ? 0 : 1) + (session == null ? 0 : 1) != 1)
      throw new IllegalArgumentException("Pass one ID, --name LABEL or --session SESSION");
    if (session != null) Lease.checkSession(session);
    if (name != null) SandboxProfile.checkName("--name", name);
    if (id != null) Lease.uuid(id);
    try (var s = service()) {
      if (session != null) return new SessionExec(s, command).run(session);
      var l = s.store.runningGuest(name == null ? id : SandboxLab.resolve(s.list(), name));
      return s.guest(l).exec(command, s.remaining(l));
    }
  }

  @Command(
      name = "job-start",
      description = "Start a background guest command with closed stdin.",
      footer = "Append -- COMMAND [ARG...]. Arguments including @file are literal.")
  int jobStart(@Parameters(index = "0", paramLabel = "ID") String id) throws Exception {
    requireCommand();
    return GuestJob.start(id, command).run(this);
  }

  @Command(name = "job-status", description = "Read the background job state and exit code.")
  int jobStatus(
      @Parameters(index = "0", paramLabel = "ID") String id,
      @Parameters(index = "1", paramLabel = "JOB") String job)
      throws Exception {
    return new GuestJob(id, job, "status", List.of()).run(this);
  }

  @Command(name = "job-logs", description = "Read bounded stdout and stderr for a guest job.")
  int jobLogs(
      @Parameters(index = "0", paramLabel = "ID") String id,
      @Parameters(index = "1", paramLabel = "JOB") String job)
      throws Exception {
    return new GuestJob(id, job, "logs", List.of()).run(this);
  }

  @Command(name = "job-result", description = "Wait for a job and return its output and exit code.")
  int jobResult(
      @Parameters(index = "0", paramLabel = "ID") String id,
      @Parameters(index = "1", paramLabel = "JOB") String job)
      throws Exception {
    return new GuestJob(id, job, "result", List.of()).run(this);
  }

  @Command(name = "sync", description = "Upload changed project files from a Git working tree.")
  int sync(
      @Parameters(index = "0", paramLabel = "SOURCE") Path source,
      @Parameters(index = "1", paramLabel = "ID:/absolute/path") String target)
      throws Exception {
    int colon = target.indexOf(':');
    if (colon < 1) throw new IllegalArgumentException("Use ID:/absolute/guest/path");
    String id = target.substring(0, colon);
    Lease.uuid(id);
    var sync = new ProjectSync(source, Path.of(target.substring(colon + 1)));
    try (var s = service()) {
      var l = s.store.runningGuest(id);
      var result = sync.run(s.guest(l), s.remaining(l));
      return print(
          Map.of(
              "id", id, "status", "synced", "uploaded", result.uploaded(), "base", result.base()));
    }
  }

  @Command(
      name = "forward",
      description = "Forward a local loopback TCP port to the guest until timeout or lease expiry.")
  int forward(
      @Parameters(index = "0", paramLabel = "ID") String id,
      @Option(
              names = "--guest-port",
              required = true,
              paramLabel = "PORT",
              description = "Guest loopback service port.")
          int port,
      @Option(
              names = "--local-port",
              paramLabel = "PORT",
              description = "Local loopback port (default: guest port).")
          Integer local)
      throws Exception {
    var forward = new GuestForward(id, local == null ? port : local, port);
    try (var service = service()) {
      var lease = service.store.runningGuest(id);
      return forward.run(service.guest(lease), service.remaining(lease));
    }
  }

  @Command(name = "copy", description = "Upload a local file or directory to a sandbox.")
  int copy(
      @Parameters(index = "0", paramLabel = "SOURCE") String source,
      @Parameters(index = "1", paramLabel = "ID:/absolute/path") String target)
      throws Exception {
    int colon = target.indexOf(':');
    if (colon < 1 || !target.substring(colon + 1).startsWith("/"))
      throw new IllegalArgumentException("Use ID:/absolute/guest/path");
    try (var s = service()) {
      var l = s.store.runningGuest(target.substring(0, colon));
      int status = s.guest(l).copy(source, target.substring(colon + 1), s.remaining(l));
      return status == 0 ? print(Map.of("id", l.id(), "status", "copied")) : status;
    }
  }

  @Command(name = "patch", description = "Export guest edits as a Git patch for review.")
  int patch(
      @Parameters(index = "0", paramLabel = "SOURCE") Path source,
      @Parameters(index = "1", paramLabel = "ID:/absolute/path") String workspace,
      @Parameters(index = "2", paramLabel = "PATCH") Path output,
      @Option(
              names = "--base",
              required = true,
              paramLabel = "DIGEST",
              description = "Base digest returned by sandbox sync.")
          String base,
      @Option(
              names = "--max-bytes",
              paramLabel = "N",
              defaultValue = "268435456",
              description = "Maximum file bytes per tree (default 256 MiB).")
          long limit)
      throws Exception {
    var request = ProjectPatch.parse(source, workspace, output, base, limit);
    try (var s = service()) {
      var l = s.store.runningGuest(request.id());
      long bytes = request.write(s.guest(l), s.remaining(l));
      return print(
          Map.of(
              "id",
              l.id(),
              "status",
              "exported",
              "path",
              request.target().toString(),
              "bytes",
              bytes));
    }
  }

  @Command(name = "pull", description = "Download a guest file or directory without overwriting.")
  int pull(
      @Parameters(index = "0", paramLabel = "ID:/absolute/path") String source,
      @Parameters(index = "1", paramLabel = "DESTINATION") Path destination,
      @Option(
              names = "--max-bytes",
              paramLabel = "N",
              defaultValue = "1073741824",
              description = "Maximum total file bytes (default 1 GiB).")
          long limit)
      throws Exception {
    var request = GuestPull.parse(source, destination, limit);
    try (var s = service()) {
      var l = s.store.runningGuest(request.id());
      request.download(s.guest(l), s.remaining(l));
      return print(Map.of("id", l.id(), "status", "pulled", "path", request.target().toString()));
    }
  }

  @Command(
      name = "run",
      description = "Provision one guest, run a command and clean up.",
      footer = COMMAND_HELP)
  int run(
      @Mixin Creation shape,
      @Option(
              names = "--keep-on-failure",
              description = "Retain the guest on failure until expiry and garbage collection.")
          boolean keep)
      throws Exception {
    requireCommand();
    var p = SandboxProfile.load(file);
    var recipe = shape.recipe();
    var request = new SandboxService.Request(shape.os, shape.resolve(p), 1, null);
    try (var s = service(p)) {
      var l = s.lock(() -> s.provision(request, false).get(0));
      boolean success = false;
      try {
        s.ready(l);
        if (recipe != null) recipe.install(s, l);
        event("ready", l);
        int code = s.guest(l).exec(command, s.remaining(l));
        success = code == 0;
        return code;
      } finally {
        if (success || !keep)
          s.lock(
              () -> {
                s.removeAfterRun(l);
                return null;
              });
        else event("retained", l);
      }
    }
  }

  @Command(
      name = "agent",
      description = "Run a coding agent in a sandbox. Read the prompt from stdin.")
  int agent(@Mixin SandboxAgent agent) throws Exception {
    return agent.run(this);
  }

  @Command(
      name = "extend",
      description = "Add time to a running sandbox lease within limits.maxTtl.")
  int extend(
      @Parameters(index = "0", paramLabel = "ID") String id,
      @Option(
              names = "--ttl",
              paramLabel = "DURATION",
              required = true,
              description = "Time to add to the current expiry, e.g. 15m.")
          String ttl)
      throws Exception {
    Lease.uuid(id);
    var extra = SandboxProfile.duration(ttl);
    var p = SandboxProfile.load(file);
    try (var s = service(p)) {
      var lease = s.lock(() -> s.store.extend(id, extra, p.limits().maxTtl()));
      return print(view(lease, "running"));
    }
  }

  @Command(name = "reset", description = "Replace a sandbox with a clean guest and a new ID.")
  int reset(@Parameters(index = "0", paramLabel = "ID") String id) throws Exception {
    try (var s = service()) {
      var replacement = s.lock(() -> s.reset(id));
      s.ready(replacement);
      return print(view(replacement, "ready"));
    }
  }

  @Command(name = "snapshot", description = "Save the running guest memory and disk.")
  int snapshot(
      @Parameters(index = "0", paramLabel = "ID") String id,
      @Parameters(index = "1", paramLabel = "NAME") String name)
      throws Exception {
    try (var s = service()) {
      return s.lock(
          () -> {
            var l = s.usable(id);
            s.checkSnapshotSpace(l);
            s.libvirt().checked(l, d -> Snapshots.create(d, l, name));
            return print(Map.of("id", id, "snapshot", name, "status", "saved"));
          });
    }
  }

  @Command(name = "snapshots", description = "List saved snapshots for a sandbox.")
  int snapshots(@Parameters(index = "0", paramLabel = "ID") String id) throws Exception {
    try (var s = service()) {
      var l = s.find(id).lease();
      s.libvirt().checked(l, d -> print(Snapshots.list(d, l)));
      return 0;
    }
  }

  @Command(
      name = "restore",
      description = "Restore a snapshot, wait for readiness and set the guest clock.")
  int restore(
      @Parameters(index = "0", paramLabel = "ID") String id,
      @Parameters(index = "1", paramLabel = "NAME") String name)
      throws Exception {
    try (var s = service()) {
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
