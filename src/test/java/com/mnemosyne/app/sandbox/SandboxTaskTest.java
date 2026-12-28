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
  @TempDir Path dir;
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
      var file = "configs/task.example.yml";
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
}
