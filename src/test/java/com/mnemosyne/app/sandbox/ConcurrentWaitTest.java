package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(10)
class ConcurrentWaitTest {
  private static final String ID = "sb-" + "ef".repeat(16);
  @TempDir Path state;

  private Guest guest() {
    return new Guest(
        "hv.example.com", 22, "deploy", "/keys/host", "/keys/guest", "192.0.2.10", ID, state, null);
  }

  @Test
  void simultaneousFirstProbesCanPublishTheSameKey() throws Exception {
    var barrier = new CyclicBarrier(3);
    var pool = Executors.newFixedThreadPool(3);
    Callable<Void> wait =
        () -> {
          guest()
              .awaitReady(
                  Duration.ofSeconds(3),
                  file -> {
                    try {
                      barrier.await(3, TimeUnit.SECONDS);
                    } catch (Exception ex) {
                      throw new AssertionError(ex);
                    }
                    return List.of("sh", "-c", "echo same > \"$1\"", "probe", file.toString());
                  });
          return null;
        };
    try {
      for (var result : pool.invokeAll(List.of(wait, wait, wait))) result.get();
    } finally {
      pool.shutdownNow();
    }
    assertThat(state)
        .isDirectoryContaining("glob:**.known_hosts")
        .isDirectoryNotContaining("glob:**.pending");
    assertThat(state.resolve(ID + ".known_hosts")).hasContent("same");
  }

  @Test
  void conflictingFirstContactCannotReplaceThePublishedKey() {
    Path pin = state.resolve(ID + ".known_hosts");
    assertThatThrownBy(
            () ->
                guest()
                    .awaitReady(
                        Duration.ofSeconds(3),
                        file ->
                            List.of(
                                "sh",
                                "-c",
                                "echo first > \"$1\"; echo different > \"$2\"",
                                "probe",
                                pin.toString(),
                                file.toString())))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("conflicting SSH host key");
    assertThat(pin).hasContent("first");
    assertThat(state).isDirectoryNotContaining("glob:**.pending");
  }
}
