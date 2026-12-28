package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
class GuestCancellationTest {
  public static void main(String[] args) throws Exception {
    GuestProcess.STREAM.run(
        List.of("sh", "-c", "sleep 30 & echo ready; wait"), Duration.ofSeconds(40));
  }

  @Test
  void terminatingTheRunnerClosesTheTransportAndItsProxy() throws Exception {
    var runner =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                GuestCancellationTest.class.getName())
            .start();
    var unrelated = new ProcessBuilder("sleep", "30").start();
    List<ProcessHandle> children = List.of();
    try {
      var output = runner.inputReader();
      assertThat(output.readLine()).isEqualTo("ready");
      children = runner.descendants().toList();
      assertThat(children).hasSize(2);
      runner.toHandle().destroy();
      assertThat(runner.waitFor(5, TimeUnit.SECONDS)).isTrue();
      assertThat(children).noneMatch(ProcessHandle::isAlive);
      assertThat(output.readLine()).isNull();
      runner.getErrorStream().transferTo(java.io.OutputStream.nullOutputStream());
      assertThat(unrelated.isAlive()).isTrue();
    } finally {
      children.forEach(ProcessHandle::destroyForcibly);
      runner.destroyForcibly();
      unrelated.destroyForcibly();
    }
  }
}
