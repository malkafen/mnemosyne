package com.mnemosyne.app.sandbox;

import static com.mnemosyne.app.sandbox.SandboxCliTest.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;

class SandboxTaskTest {
  @TempDir(factory = RealTempDir.class)
  Path dir;

  private final Guest guest = mock(Guest.class);
  private static final Duration TIME = Duration.ofSeconds(10);

  private MockedConstruction<SandboxService> services() {
    return mockConstruction(
        SandboxService.class,
        (s, c) -> {
          when(s.lock(any()))
              .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
          when(s.provision(any(), anyBoolean())).thenReturn(List.of(L));
          when(s.guest(L)).thenReturn(guest);
          when(s.remaining(L)).thenReturn(TIME);
        });
  }

  private String task(String body) throws IOException {
    return Files.writeString(dir.resolve("task.yml"), "os: debian-13\n" + body + "\n").toString();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{}",
        "run: []",
        "run: [null]",
        "run: [false]",
        "run: [17]",
        "run: [echo]\nworkspace: .",
        "run: [echo]\nworkspace: nested/..",
        "run: [echo]\nsetup: ['']",
        "run: [echo]\nartifacts: ['logs/**']",
        "run: [echo]\nartifacts: [null]",
        "run: [echo]\nartifacts: ['logs/file[0]']",
        "run: [echo]\nartifacts: ['']",
        "run: [echo]\ncpuMode: null",
        "run: [echo]\nkeepOnFailure: null",
        "run: [' ']",
        "run: [echo]\nkeepOnFailure: 'true'",
        "run: [echo]\nworkspace: ..",
        "run: [echo]\nworkspace: /",
        "run: [echo]\ncpuMode: custom",
        "run: [echo]\nartifacts: [../logs]",
        "run: [echo]\nartifacts: ['target/*/log']",
        "run: [echo]\nartifacts: [/etc]",
        "run: [echo]\nartifacts: ['.']",
        "run: [echo]\nsetup: null",
        "run: [echo]\nenvironment: ../bad",
        "run: [echo]\ncpu: 999",
        "run: [echo]\nprofile: other",
        "run: [echo]\nrun: [ls]"
      })
  void validatesBeforeOpeningTheConnection(String body) throws Exception {
    try (var services = services()) {
      assertEquals(2, SandboxCli.execute("task", "-f", task(body), "--profile", FILE));
      assertTrue(services.constructed().isEmpty());
    }
  }

  @Test
  void rejectsExistingOutputAndLinkedWorkspace() throws Exception {
    try (var services = services()) {
      initRepository(dir);
      assertEquals(
          2,
          SandboxCli.execute(
              "-f", FILE, "task", "-f", task("run: [echo]\nworkspace: nested/.."), "--dry-run"));
      String file = task("run: [echo]\nartifacts: [result]");
      assertEquals(
          2, SandboxCli.execute("-f", FILE, "task", "-f", file, "--output", dir.toString()));
      Files.createSymbolicLink(dir.resolve("project"), dir);
      assertEquals(
          2, SandboxCli.execute("-f", FILE, "task", "-f", task("run: [echo]\nworkspace: project")));
      assertTrue(services.constructed().isEmpty());
    }
  }

  @Test
  void previewsExampleWithExplicitCpuModeWithoutRunningSteps() throws Exception {
    try (var services = services()) {
      initRepository(dir);
      var file =
          Files.copy(Path.of("configs/task.example.yml"), dir.resolve("task.yml")).toString();
      assertEquals(0, SandboxCli.execute("task", "-f", file, "--profile", FILE, "--dry-run"));
      var s = services.constructed().get(0);
      verify(s)
          .provision(
              argThat(
                  r ->
                      r.specs().cpuMode().value().equals("host-passthrough")
                          && r.name().equals("backend-tests")
                          && r.specs().ttl().equals(Duration.ofHours(1))),
              eq(true));
      verify(s, never()).ready(any());
      verify(s, never()).removeAfterRun(any());
      assertTrue(TaskDefinition.load(Path.of(file)).environmentScript().contains("openjdk-21"));
      verifyNoInteractions(guest);
    }
  }

  @Test
  void installsSyncsRunsInOrderAndRemovesOnSuccess() throws Exception {
    initRepository(dir);
    when(guest.pinnedCommand(any())).thenReturn(List.of("sh", "-c", "! read line"));
    try (var services = services();
        var syncs = mockConstruction(ProjectSync.class)) {
      var file =
          task(
              "workspace: .\nenvironment: custom\nsetup: [prepare]\nrun: [build]\nkeepOnFailure: true");
      assertEquals(0, SandboxCli.execute("-f", FILE, "task", "-f", file));
      var sync = syncs.constructed().get(0);
      var s = services.constructed().get(0);
      var order = inOrder(s, sync, guest);
      order.verify(s).ready(L);
      order.verify(sync).run(guest, TIME);
      order.verify(guest).pinnedCommand(argThat(a -> a.get(2).endsWith("/custom.sh")));
      order.verify(guest).pinnedCommand(argThat(a -> a.get(2).endsWith("\nprepare")));
      order.verify(guest).pinnedCommand(argThat(a -> a.get(2).endsWith("\nbuild")));
      order.verify(s).removeAfterRun(L);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void collectsArtifactsAfterFirstFailureAndRespectsRetention(boolean keep) throws Exception {
    when(guest.pinnedCommand(any())).thenReturn(List.of("sh", "-c", "exit 17"));
    try (var services = services();
        var pulls = mockConstruction(GuestPull.class)) {
      var file =
          task("setup: [prepare]\nrun: [build]\nartifacts: [reports]\nkeepOnFailure: " + keep);
      assertEquals(
          17,
          SandboxCli.execute(
              "task",
              "--file",
              file,
              "--profile",
              FILE,
              "--output",
              dir.resolve("out").toString()));
      verify(guest).pinnedCommand(any());
      verify(pulls.constructed().get(0)).download(guest, TIME, List.of("reports"));
      verify(services.constructed().get(0), times(keep ? 0 : 1)).removeAfterRun(L);
    }
  }

  @Test
  void cleansUpAfterTransportFailureByDefault() throws Exception {
    when(guest.pinnedCommand(any())).thenThrow(new IOException("guest unavailable"));
    try (var services = services()) {
      assertEquals(1, SandboxCli.execute("-f", FILE, "task", "-f", task("run: [build]")));
      verify(services.constructed().get(0)).removeAfterRun(L);
    }
  }

  private void initRepository(Path root) throws Exception {
    assertEquals(0, new ProcessBuilder("git", "init", "-q", root.toString()).start().waitFor());
  }

  @Test
  void invalidOutputAndArtifactSettingsNeverAllocateAGuest() throws Exception {
    try (var services = services()) {
      var file = task("run: [pwd]");
      assertEquals(
          2,
          SandboxCli.execute(
              "-f", FILE, "task", "-f", file, "--output", dir.resolve("out").toString()));
      assertEquals(2, SandboxCli.execute("-f", FILE, "task", "-f", file, "--max-bytes", "0"));
      file = task("run: [pwd]\nartifacts:\n" + "  - report\n".repeat(129));
      assertEquals(2, SandboxCli.execute("-f", FILE, "task", "-f", file, "--dry-run"));
      assertTrue(services.constructed().isEmpty());
    }
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 19})
  void actualShellStepsSyncAndRetrieveOnlyRequestedReports(int status) throws Exception {
    var source = Files.createDirectory(dir.resolve("repo"));
    initRepository(source);
    Files.writeString(source.resolve("input"), "content");
    Files.writeString(source.resolve(".gitignore"), "*.ignored\n");
    Files.writeString(source.resolve("private.ignored"), "excluded");
    var file =
        task(
            """
        workspace: repo
        setup:
          - test ! -e private.ignored
          - mkdir -p reports
        run:
          - cat input > reports/build.log
          - printf other > reports/other
          - exit %d
        artifacts:
          - reports/*.log
        keepOnFailure: true
        """
                .formatted(status));
    var out = dir.resolve("out");
    localGuest();
    try (var services = services()) {
      assertEquals(
          status, SandboxCli.execute("-f", FILE, "task", "-f", file, "--output", out.toString()));
      assertEquals("content", Files.readString(out.resolve("reports/build.log")));
      assertFalse(Files.exists(out.resolve("reports/other")));
      assertFalse(Files.exists(out.resolve("input")));
      verify(services.constructed().get(0), times(status == 0 ? 1 : 0)).removeAfterRun(L);
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void artifactOverflowKeepsNoPartialOutputAndRespectsRetention(boolean keep) throws Exception {
    var file = task("run: ['printf hello > report']\nartifacts: [report]\nkeepOnFailure: " + keep);
    var out = dir.resolve("out");
    localGuest();
    try (var services = services()) {
      assertEquals(
          1,
          SandboxCli.execute(
              "-f", FILE, "task", "-f", file, "--output", out.toString(), "--max-bytes", "4"));
      assertFalse(Files.exists(out));
      verify(services.constructed().get(0), times(keep ? 0 : 1)).removeAfterRun(L);
    }
  }

  private void localGuest() throws Exception {
    when(guest.id()).thenReturn(L.id());
    var project = dir.resolve("guest's working directory").toString();
    when(guest.pinnedCommand(anyList()))
        .thenAnswer(
            i -> {
              List<String> args = i.getArgument(0);
              assertEquals("/tmp/project", args.get(4));
              var command = new java.util.ArrayList<>(args);
              command.set(4, project);
              return command;
            });
  }

  @ParameterizedTest
  @ValueSource(strings = {"host-model", "host-passthrough"})
  void taskUsesProfileCpuUnlessExplicitlyOverridden(String profileMode) throws Exception {
    var config = Files.readString(Path.of(FILE)) + "\ncpuMode: " + profileMode + "\n";
    Path path = Files.writeString(dir.resolve("profile.yml"), config);
    var profile = SandboxProfile.load(path);
    var file = Path.of(task("run: [pwd]"));
    var inherited = TaskDefinition.load(file).request(profile);
    assertEquals(profileMode, profile.defaults().cpuMode().value());
    assertEquals(profileMode, inherited.specs().cpuMode().value());
    String override = profileMode.equals("host-model") ? "host-passthrough" : "host-model";
    var other =
        TaskDefinition.load(Path.of(task("run: [pwd]\ncpuMode: " + override))).request(profile);
    assertEquals(override, other.specs().cpuMode().value());
    assertEquals(
        profileMode, profile.resolve("debian-13", null, null, null, null).cpuMode().value());
  }

  @ParameterizedTest
  @ValueSource(strings = {"python", "java-21", "golang", "nodejs", "docker", "android"})
  void taskLoadsTheSameRecipesAsPrepare(String name) throws Exception {
    var task = TaskDefinition.load(Path.of(task("environment: " + name + "\nrun: [pwd]")));
    assertEquals(SandboxEnvironment.load(name).script(), task.environmentScript());
  }

  @Test
  void expiredLeaseDoesNotStartTheNextCommand() throws Exception {
    var first = dir.resolve("started");
    var second = dir.resolve("unexpected");
    when(guest.pinnedCommand(anyList()))
        .thenAnswer(
            i -> {
              List<String> argv = i.getArgument(0);
              return List.of("touch", (argv.get(2).endsWith("pwd") ? first : second).toString());
            });
    try (var services =
        mockConstruction(
            SandboxService.class,
            (s, c) -> {
              when(s.lock(any()))
                  .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
              when(s.provision(any(), eq(false))).thenReturn(List.of(L));
              when(s.guest(L)).thenReturn(guest);
              when(s.remaining(L))
                  .thenReturn(TIME)
                  .thenThrow(new IllegalStateException("Sandbox lease expired"));
            })) {
      var file = task("setup: [pwd]\nrun: [build]");
      assertEquals(1, SandboxCli.execute("task", "-f", file, "--profile", FILE));
      verify(services.constructed().get(0)).removeAfterRun(L);
      assertTrue(Files.exists(first));
      assertFalse(Files.exists(second));
    }
  }
}
