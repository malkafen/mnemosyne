package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SandboxAgentTest {
  private static final Lease L = SandboxCliTest.L;

  @ParameterizedTest
  @ValueSource(
      strings = {
        "--kind ../bad",
        "--kind custom --write",
        "--kind custom --install",
        "--kind claude --workdir relative",
        "--kind codex --workdir /a/../b",
        "--kind codex --workdir /"
      })
  void rejectsInvalidRequestsBeforeConnecting(String flags) {
    try (var services = mockConstruction(SandboxService.class)) {
      assertThat(SandboxCli.execute(("agent " + L.id() + " " + flags).split(" "))).isEqualTo(2);
      assertThat(services.constructed()).isEmpty();
    }
  }

  @Test
  void syncsAfterReadinessAndPropagatesExit(@TempDir Path repo) throws Exception {
    var guest = mock(Guest.class);
    var limit = Duration.ofSeconds(3);
    when(guest.exec(any(), eq(limit))).thenReturn(17);
    try (var services =
            mockConstruction(
                SandboxService.class,
                (s, ctx) -> {
                  when(s.usable(L.id())).thenReturn(L);
                  when(s.remaining(L)).thenReturn(limit);
                  when(s.guest(L)).thenReturn(guest);
                });
        var uploads = mockConstruction(ProjectSync.class)) {
      assertThat(
              SandboxCli.execute(
                  "agent",
                  L.id(),
                  "--kind",
                  "codex",
                  "--write",
                  "--source",
                  repo.toString(),
                  "-f",
                  SandboxCliTest.FILE))
          .isEqualTo(17);
      var s = services.constructed().get(0);
      var upload = uploads.constructed().get(0);
      var order = inOrder(s, upload, guest);
      order.verify(s).usable(L.id());
      order.verify(s).ready(L);
      order.verify(upload).run(guest, limit);
      order.verify(guest).exec(argThat(c -> c.contains("workspace-write")), eq(limit));
      verify(s, never()).remove(any());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"codex", "claude"})
  void installsInGuestHomeAndPreservesPrompt(String kind, @TempDir Path home) throws Exception {
    var bin = Files.createDirectories(home.resolve(".local/bin"));
    var stub =
        Files.writeString(
            bin.resolve("npm"),
            """
        #!/bin/sh
        set -e
        printf '%s\\n' "$@" > package-arguments
        test ! -t 0
        /bin/cp "$HOME/mock-agent" "$HOME/.local/bin/$TOOL"
        """);
    assertThat(stub.toFile().setExecutable(true)).isTrue();
    var tool =
        Files.writeString(
            home.resolve("mock-agent"),
            """
        #!/bin/sh
        pwd
        printf '%s\\n' "$@"
        /bin/cat
        """);
    assertThat(tool.toFile().setExecutable(true)).isTrue();
    var request = new SandboxAgent();
    request.kind = kind;
    request.workdir = Files.createDirectory(home.resolve("work $(false) ' $1"));
    request.install = true;
    request.id = L.id();
    var builder =
        new ProcessBuilder(request.command()).directory(home.toFile()).redirectErrorStream(true);
    builder.environment().put("HOME", home.toString());
    builder.environment().put("TOOL", kind);
    builder.environment().put("PATH", bin.toString());
    var process = builder.start();
    try (var out = process.getOutputStream()) {
      out.write("prompt $(false)".getBytes());
    }
    var output = new String(process.getInputStream().readAllBytes());
    assertThat(process.waitFor()).as(output).isZero();
    assertThat(output)
        .contains(
            request.workdir.toString(),
            "prompt $(false)",
            kind.equals("codex") ? "read-only" : "Read,Glob,Grep");
    assertThat(Files.readString(home.resolve("package-arguments")))
        .contains(kind.equals("codex") ? "@openai/codex" : "@anthropic-ai/claude-code");
  }

  @Test
  void customWrapperReceivesOnlyItsOwnPath() {
    var request = new SandboxAgent();
    request.kind = "local-runner";
    request.id = L.id();
    request.workdir = Path.of("/tmp/project");
    assertThat(request.command())
        .endsWith("/tmp/project", "", "/usr/local/lib/mnemosyne/agents/local-runner");
  }

  @Test
  void failureToSyncStopsBeforeTransmittingThePrompt(@TempDir Path repo) throws Exception {
    var guest = mock(Guest.class);
    try (var services =
            mockConstruction(
                SandboxService.class,
                (s, c) -> {
                  when(s.usable(L.id())).thenReturn(L);
                  when(s.guest(L)).thenReturn(guest);
                  when(s.remaining(L)).thenReturn(Duration.ofSeconds(5));
                });
        var uploads =
            mockConstruction(
                ProjectSync.class,
                (sync, c) -> {
                  doThrow(new java.io.IOException("sync failure")).when(sync).run(any(), any());
                })) {
      assertThat(
              SandboxCli.execute(
                  "agent",
                  L.id(),
                  "--kind",
                  "codex",
                  "--source",
                  repo.toString(),
                  "-f",
                  SandboxCliTest.FILE))
          .isOne();
      verify(uploads.constructed().get(0)).run(guest, Duration.ofSeconds(5));
      verifyNoInteractions(guest);
      verify(services.constructed().get(0), never()).removeAfterRun(any());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"codex", "claude"})
  void usesInstalledCliWithoutRunningNpmAndRestrictsWriteTools(String kind, @TempDir Path home)
      throws Exception {
    Path bin = Files.createDirectories(home.resolve(".local/bin"));
    var tool = Files.writeString(bin.resolve(kind), "#!/bin/sh\nprintf '%s\\n' \"$@\"\nexit 43\n");
    assertThat(tool.toFile().setExecutable(true)).isTrue();
    var npm = Files.writeString(bin.resolve("npm"), "#!/bin/sh\nexit 13\n");
    assertThat(npm.toFile().setExecutable(true)).isTrue();
    var request = new SandboxAgent();
    request.id = L.id();
    request.kind = kind;
    request.workdir = home;
    request.install = true;
    request.write = true;
    var process = start(request, home, bin);
    assertThat(process.waitFor()).isEqualTo(43);
    String output = new String(process.getInputStream().readAllBytes());
    if (kind.equals("codex"))
      assertThat(output)
          .contains("workspace-write", "--sandbox")
          .doesNotContain("danger-full-access");
    else
      assertThat(output)
          .contains("Edit,Write", "--disallowedTools", "mcp__*")
          .doesNotContain("Bash");
  }

  @Test
  void refusesMissingToolAndPreservesInstallFailure(@TempDir Path home) throws Exception {
    var bin = Files.createDirectories(home.resolve(".local/bin"));
    var npm =
        Files.writeString(
            bin.resolve("npm"), "#!/bin/sh\nif read line; then exit 91; fi\nexit 32\n");
    assertThat(npm.toFile().setExecutable(true)).isTrue();
    var request = new SandboxAgent();
    request.id = L.id();
    request.kind = "codex";
    request.workdir = home.resolve("missing");
    assertThat(start(request, home, bin).waitFor()).isEqualTo(2);
    request.workdir = home;
    assertThat(start(request, home, bin).waitFor()).isEqualTo(127);
    request.install = true;
    assertThat(start(request, home, bin).waitFor()).isEqualTo(32);
  }

  private Process start(SandboxAgent request, Path home, Path bin) throws Exception {
    var builder =
        new ProcessBuilder(request.command()).directory(home.toFile()).redirectErrorStream(true);
    builder.environment().put("HOME", home.toString());
    builder.environment().put("PATH", bin.toString());
    var process = builder.start();
    process.getOutputStream().close();
    return process;
  }
}
