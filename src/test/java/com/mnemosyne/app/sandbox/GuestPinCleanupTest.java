package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(15)
class GuestPinCleanupTest {
  private static final String ID = "sb-" + "ef".repeat(16);

  private static Guest guest(Path state) {
    return new Guest(
        "hv.example.com", 22, "deploy", "/keys/host", "/keys/guest", "192.0.2.10", ID, state, null);
  }

  public static void main(String[] args) throws Exception {
    guest(Path.of(args[0]))
        .awaitReady(
            Duration.ofSeconds(30),
            file -> {
              System.out.println(file);
              LockSupport.parkNanos(TimeUnit.SECONDS.toNanos(30));
              return List.of("false");
            });
  }

  @Test
  void cleanupSkipsLiveProbesButReclaimsTheirFilesAfterAKill(@TempDir Path state) throws Exception {
    var runner =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                GuestPinCleanupTest.class.getName(),
                state.toString())
            .start();
    Path pending;
    try {
      pending = Path.of(runner.inputReader().readLine());
      guest(state).forget();
      assertThat(pending).exists();
    } finally {
      runner.destroyForcibly();
      assertThat(runner.waitFor(5, TimeUnit.SECONDS)).isTrue();
    }
    guest(state)
        .awaitReady(
            Duration.ofSeconds(3),
            file -> List.of("sh", "-c", "echo recovered > \"$1\"", "probe", file.toString()));
    assertThat(state.resolve(ID + ".known_hosts")).hasContent("recovered");
    guest(state).forget();
    assertThat(state).isEmptyDirectory();
  }

  @Test
  void cleanupOnlyRemovesRegularProvisionalFilesOfThisId(@TempDir Path state) throws Exception {
    Path stale = Files.writeString(state.resolve(ID + "-456.pending"), "key");
    Path other = Files.createFile(state.resolve("sb-" + "aa".repeat(16) + "-456.pending"));
    Path unrelated = Files.createFile(state.resolve(ID + "-notes.pending"));
    Path link = Files.createSymbolicLink(state.resolve(ID + "-123.pending"), other);
    Path directory = Files.createDirectory(state.resolve(ID + "-789.pending"));
    guest(state).forget();
    assertThat(stale).doesNotExist();
    assertThat(other).exists();
    assertThat(unrelated).exists();
    assertThat(link).isSymbolicLink();
    assertThat(directory).isDirectory();
  }
}
