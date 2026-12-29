package com.mnemosyne.app.sandbox;

import static com.mnemosyne.app.sandbox.SandboxCli.print;

import java.nio.file.Path;
import java.util.Map;
import picocli.CommandLine.*;

final class SandboxTransferCommands {
  private SandboxTransferCommands() {}

  @Command(name = "sync", description = "Upload changed project files from a Git working tree.")
  static final class Sync extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "SOURCE")
    Path source;

    @Parameters(index = "1", paramLabel = "ID:/absolute/path")
    String target;

    @Override
    public Integer call() throws Exception {
      int colon = target.indexOf(':');
      if (colon < 1) throw new IllegalArgumentException("Use ID:/absolute/guest/path");
      String id = target.substring(0, colon);
      Lease.uuid(id);
      var sync = new ProjectSync(source, Path.of(target.substring(colon + 1)));
      try (var s = cli.service()) {
        var l = s.store.runningGuest(id);
        var result = sync.run(s.guest(l), s.remaining(l));
        return print(
            Map.of(
                "id",
                id,
                "status",
                "synced",
                "uploaded",
                result.uploaded(),
                "base",
                result.base()));
      }
    }
  }

  @Command(name = "copy", description = "Upload a local file or directory to a sandbox.")
  static final class Copy extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "SOURCE")
    String source;

    @Parameters(index = "1", paramLabel = "ID:/absolute/path")
    String target;

    @Override
    public Integer call() throws Exception {
      int colon = target.indexOf(':');
      if (colon < 1 || !target.substring(colon + 1).startsWith("/"))
        throw new IllegalArgumentException("Use ID:/absolute/guest/path");
      try (var s = cli.service()) {
        var l = s.store.runningGuest(target.substring(0, colon));
        int status = s.guest(l).copy(source, target.substring(colon + 1), s.remaining(l));
        return status == 0 ? print(Map.of("id", l.id(), "status", "copied")) : status;
      }
    }
  }

  @Command(name = "patch", description = "Export guest edits as a Git patch for review.")
  static final class Patch extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "SOURCE")
    Path source;

    @Parameters(index = "1", paramLabel = "ID:/absolute/path")
    String workspace;

    @Parameters(index = "2", paramLabel = "PATCH")
    Path output;

    @Option(
        names = "--base",
        required = true,
        paramLabel = "DIGEST",
        description = "Base digest returned by sandbox sync.")
    String base;

    @Option(
        names = "--max-bytes",
        paramLabel = "N",
        defaultValue = "268435456",
        description = "Maximum file bytes per tree (default 256 MiB).")
    long limit;

    @Override
    public Integer call() throws Exception {
      var request = ProjectPatch.parse(source, workspace, output, base, limit);
      try (var s = cli.service()) {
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
  }

  @Command(name = "pull", description = "Download a guest file or directory without overwriting.")
  static final class Pull extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID:/absolute/path")
    String source;

    @Parameters(index = "1", paramLabel = "DESTINATION")
    Path destination;

    @Option(
        names = "--max-bytes",
        paramLabel = "N",
        defaultValue = "1073741824",
        description = "Maximum total file bytes (default 1 GiB).")
    long limit;

    @Override
    public Integer call() throws Exception {
      var request = GuestPull.parse(source, destination, limit);
      try (var s = cli.service()) {
        var l = s.store.runningGuest(request.id());
        request.download(s.guest(l), s.remaining(l));
        return print(Map.of("id", l.id(), "status", "pulled", "path", request.target().toString()));
      }
    }
  }
}
