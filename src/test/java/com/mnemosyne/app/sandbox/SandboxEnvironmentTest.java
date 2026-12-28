package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedConstruction;

class SandboxEnvironmentTest {
  private static final Lease LEASE = SandboxCliTest.L;
  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  @Test
  void allBundledEnvironmentsIncludeSetupAndParseAsShell() throws Exception {
    for (var name : SandboxEnvironment.NAMES) {
      var recipe = SandboxEnvironment.load(name);
      assertThat(recipe.script()).contains("apt-get install", "git ");
      assertThat(new ProcessBuilder("sh", "-n", "-c", recipe.script()).start().waitFor()).isZero();
    }
  }

  @Test
  void refusesUnknownNamesBeforeConnecting() {
    try (var services = mockConstruction(SandboxService.class)) {
      assertThat(
              SandboxCli.execute(
                  "-f",
                  SandboxCliTest.FILE,
                  "create",
                  "--os",
                  LEASE.os(),
                  "--environment",
                  "../bad"))
          .isEqualTo(2);
      assertThat(SandboxCli.execute("prepare", LEASE.id(), "--environment", "java-100"))
          .isEqualTo(2);
      assertThat(services.constructed()).isEmpty();
    }
  }

  private static MockedConstruction<SandboxService> sandbox(Guest guest) {
    return mockConstruction(
        SandboxService.class,
        (s, c) -> {
          when(s.lock(any()))
              .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
          when(s.provision(any(), anyBoolean())).thenReturn(List.of(LEASE));
          when(s.usable(LEASE.id())).thenReturn(LEASE);
          when(s.guest(LEASE)).thenReturn(guest);
          when(s.remaining(LEASE)).thenReturn(TIMEOUT);
        });
  }

  @ParameterizedTest
  @CsvSource({"0,0,1", "9,1,0"})
  void runOnlyStartsAfterSuccessfulSetup(int setup, int status, int executed) throws Exception {
    var guest = mock(Guest.class);
    when(guest.pinnedCommand(any())).thenReturn(List.of("sh", "-c", "exit " + setup));
    try (var services = sandbox(guest)) {
      assertThat(
              SandboxCli.execute(
                  "-f",
                  SandboxCliTest.FILE,
                  "run",
                  "--os",
                  LEASE.os(),
                  "--environment",
                  "python",
                  "--",
                  "pytest"))
          .isEqualTo(status);
      var s = services.constructed().get(0);
      var order = inOrder(s, guest);
      order.verify(s).ready(LEASE);
      order.verify(guest).pinnedCommand(argThat(c -> c.get(2).contains("python3-venv")));
      verify(guest, times(executed)).exec(List.of("pytest"), TIMEOUT);
      verify(s).removeAfterRun(LEASE);
    }
  }

  @Test
  void createPreviewSkipsSetupAndPrepareUsesPinnedGuest(@TempDir Path dir) throws Exception {
    var guest = mock(Guest.class);
    Path touched = dir.resolve("installed");
    when(guest.pinnedCommand(any())).thenReturn(List.of("touch", touched.toString()));
    try (var services = sandbox(guest)) {
      assertThat(
              SandboxCli.execute(
                  "-f",
                  SandboxCliTest.FILE,
                  "create",
                  "--os",
                  LEASE.os(),
                  "--dry-run",
                  "--environment",
                  "nodejs"))
          .isZero();
      verifyNoInteractions(guest);
      assertThat(
              SandboxCli.execute(
                  "-f", SandboxCliTest.FILE, "prepare", LEASE.id(), "--environment", "nodejs"))
          .isZero();
      verify(services.constructed().get(1)).ready(LEASE);
      assertThat(touched).exists();
    }
  }

  @ParameterizedTest
  @CsvSource({"create,false", "run,true", "prepare,false"})
  void failedSetupKeepsGuestsForInspection(String action, boolean keep) throws Exception {
    var guest = mock(Guest.class);
    when(guest.pinnedCommand(any()))
        .thenReturn(List.of("sh", "-c", "if read x; then exit 0; fi; exit 23"));
    try (var services = sandbox(guest)) {
      String target = action.equals("prepare") ? LEASE.id() : "--os " + LEASE.os();
      var argv =
          ("-f "
                  + SandboxCliTest.FILE
                  + " "
                  + action
                  + " "
                  + target
                  + " --environment python"
                  + (keep ? " --keep-on-failure -- pytest" : ""))
              .split(" ");
      assertThat(SandboxCli.execute(argv)).isOne();
      var s = services.constructed().get(0);
      verify(s).ready(LEASE);
      verify(s, never()).removeAfterRun(any());
      verify(s, never()).remove(any());
      verify(guest, never()).exec(any(), any());
    }
  }
}
