package com.mnemosyne.app.sandbox;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

/** Launches a guest-side agent with its prompt on stdin and credentials managed in the guest. */
final class SandboxAgent {
  @Parameters(index = "0", paramLabel = "ID")
  String id;

  @Option(
      names = "--kind",
      paramLabel = "NAME",
      required = true,
      description = "codex, claude or a guest-installed agent wrapper.")
  String kind;

  @Option(
      names = "--workdir",
      paramLabel = "PATH",
      defaultValue = "/tmp/project",
      description = "Absolute guest project path (default /tmp/project).")
  Path workdir;

  @Option(
      names = "--source",
      paramLabel = "DIRECTORY",
      description = "Sync a local Git worktree to the guest before starting.")
  Path source;

  @Option(
      names = "--install",
      description = "Install a missing Codex or Claude CLI using npm inside the guest.")
  boolean install;

  @Option(names = "--write", description = "Enable editing for Codex or Claude Code.")
  boolean write;

  private static final String START =
      """
      directory=$1
      package=$2
      shift 2
      test -d "$directory" || { echo 'Missing guest --workdir, use --source' >&2; exit 2; }
      export PATH="$HOME/.local/bin:$PATH"
      if ! command -v "$1" >/dev/null 2>&1; then
        if [ -z "$package" ]; then
          echo "Missing guest agent $1" >&2
          exit 127
        fi
        (
          cd "$HOME"
          if ! command -v npm >/dev/null 2>&1; then
            sudo -n apt-get update --error-on=any
            sudo -n env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends ca-certificates git nodejs npm
          fi
          npm install --global --prefix "$HOME/.local" --no-fund --no-audit "$package"
        ) </dev/null >&2
      fi
      cd "$directory"
      exec "$@"
      """;

  List<String> command() {
    Lease.uuid(id);
    if (!workdir.isAbsolute()
        || workdir.getNameCount() == 0
        || !workdir.normalize().equals(workdir))
      throw new IllegalArgumentException("--workdir must be below / without . or ..");
    var argv =
        new ArrayList<>(
            List.of(
                "sh",
                "-ec",
                START,
                "mnemosyne-agent",
                workdir.toString(),
                install ? packageName() : ""));
    argv.addAll(agentArgs());
    return argv;
  }

  private String packageName() {
    return switch (kind) {
      case "codex" -> "@openai/codex";
      case "claude" -> "@anthropic-ai/claude-code";
      default -> throw new IllegalArgumentException("--install requires --kind codex or claude");
    };
  }

  private List<String> agentArgs() {
    return switch (kind) {
      case "codex" ->
          List.of(
              "codex",
              "exec",
              "--skip-git-repo-check",
              "--sandbox",
              write ? "workspace-write" : "read-only",
              "-");
      case "claude" -> {
        String tools = write ? "Read,Glob,Grep,Edit,Write" : "Read,Glob,Grep";
        yield List.of(
            "claude",
            "-p",
            "--tools",
            tools,
            "--allowedTools",
            tools,
            "--disallowedTools",
            "mcp__*");
      }
      default -> {
        SandboxProfile.checkName("--kind", kind);
        if (write) throw new IllegalArgumentException("--write requires --kind codex or claude");
        yield List.of("/usr/local/lib/mnemosyne/agents/" + kind);
      }
    };
  }

  int run(SandboxCli cli) throws Exception {
    var argv = command();
    var sync = source == null ? null : new ProjectSync(source, workdir);
    try (var service = cli.service(SandboxProfile.load(cli.file))) {
      var lease = service.usable(id);
      service.ready(lease);
      var guest = service.guest(lease);
      if (sync != null) sync.run(guest, service.remaining(lease));
      return guest.exec(argv, service.remaining(lease));
    }
  }
}
