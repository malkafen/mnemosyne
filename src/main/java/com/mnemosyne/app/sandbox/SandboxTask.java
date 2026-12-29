package com.mnemosyne.app.sandbox;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import picocli.CommandLine.*;

@Command(
    name = "task",
    description = "Run a YAML task in a disposable sandbox and collect its artifacts.")
final class SandboxTask implements Callable<Integer> {
  @ParentCommand SandboxCli cli;

  @Option(
      names = "--file",
      required = true,
      paramLabel = "TASK",
      description = "YAML task definition.")
  Path file;

  @Option(
      names = "--output",
      paramLabel = "DIRECTORY",
      description = "New local directory for artifacts (default artifacts-ID).")
  Path output;

  @Option(
      names = "--max-bytes",
      defaultValue = "1073741824",
      paramLabel = "N",
      description = "Combined artifact size limit (default 1 GiB).")
  long limit;

  @Option(
      names = "--dry-run",
      description = "Preview provisioning without starting a guest or running commands.")
  boolean dry;

  @Override
  public Integer call() throws Exception {
    var profile = SandboxProfile.load(cli.file);
    var task = TaskDefinition.load(file);
    var request = task.request(profile);
    var sync = task.sync(file);
    if (limit < 1) throw new IllegalArgumentException("--max-bytes must be positive");
    if (output != null) {
      output = output.toAbsolutePath().normalize();
      if (task.artifacts.isEmpty())
        throw new IllegalArgumentException("--output requires artifacts");
      if (Files.exists(output, LinkOption.NOFOLLOW_LINKS)
          || !Files.isDirectory(output.getParent())
          || !output.getParent().toRealPath().equals(output.getParent()))
        throw new IllegalArgumentException(
            "Use a new --output under an existing directory without symlinks");
    }
    try (var s = cli.service(profile)) {
      var lease = s.lock(() -> s.provision(request, dry).get(0));
      if (dry) return preview(lease, task, request.specs(), profile);
      return execute(s, lease, task, sync);
    }
  }

  private int preview(
      Lease lease, TaskDefinition task, SandboxProfile.Specs specs, SandboxProfile profile) {
    var view = SandboxCli.view(lease, "planned");
    if (profile.macos() == null) view.put("cpuMode", specs.cpuMode().value());
    if (task.environment != null) view.put("environment", task.environment);
    view.put("artifacts", task.artifacts);
    view.put("steps", task.setup.size() + task.run.size());
    return SandboxCli.print(view);
  }

  private int execute(SandboxService service, Lease lease, TaskDefinition task, ProjectSync sync)
      throws Exception {
    boolean success = false;
    try {
      service.ready(lease);
      var guest = service.guest(lease);
      if (sync != null) sync.run(guest, service.remaining(lease));
      int code = steps(service, lease, task, guest);
      if (!task.artifacts.isEmpty()) {
        Path target = output == null ? Path.of("artifacts-" + lease.id()).toAbsolutePath() : output;
        var pull = new GuestPull(lease.id(), TaskDefinition.PROJECT.toString(), target, limit);
        pull.download(guest, service.remaining(lease), task.artifacts);
        System.err.println(
            SandboxCli.json(
                Map.of("event", "artifacts", "id", lease.id(), "path", target.toString())));
      }
      success = code == 0;
      return code;
    } finally {
      if (!success && task.keepOnFailure != null && task.keepOnFailure.booleanValue())
        SandboxCli.event("retained", lease);
      else
        service.lock(
            () -> {
              service.removeAfterRun(lease);
              return null;
            });
    }
  }

  private static int steps(SandboxService s, Lease l, TaskDefinition task, Guest guest)
      throws Exception {
    String directory = TaskDefinition.PROJECT.toString();
    var commands = new ArrayList<String>();
    if (task.environment != null) commands.add(task.environmentScript());
    commands.addAll(task.setup);
    commands.addAll(task.run);
    for (String command : commands) {
      var argv =
          List.of("sh", "-ec", "mkdir -p \"$1\"\ncd \"$1\"\nshift\n" + command, "task", directory);
      int code = GuestProcess.BATCH.run(guest.pinnedCommand(argv), s.remaining(l));
      if (code != 0) return code;
    }
    return 0;
  }
}
