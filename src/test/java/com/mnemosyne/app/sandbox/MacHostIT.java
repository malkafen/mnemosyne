package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MacHostIT {
  @TempDir Path dir;

  @Test
  void exercisesThePackagedHelperWithSimulatedMacTools() throws Exception {
    var process =
        new ProcessBuilder(
                "python3", "-I", "-B", resource("/test-macos.py"), resource("/sandbox-macos.py"))
            .inheritIO()
            .start();
    try {
      assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
      assertThat(process.exitValue()).isZero();
    } finally {
      if (process.isAlive()) process.destroyForcibly();
    }
  }

  private String resource(String name) throws Exception {
    var path = dir.resolve(name.substring(1));
    try (var input = getClass().getResourceAsStream(name)) {
      Files.copy(input, path);
    }
    return path.toString();
  }
}
