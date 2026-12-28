package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PlacementCliTest {
  @TempDir Path dir;
  private Path fleet;

  @BeforeEach
  void prepare() throws Exception {
    SandboxCliTest.profile(dir);
    fleet = Files.writeString(dir.resolve("fleet.yml"), "profiles: {east: lab.yml}");
  }

  private void reject(List<String> args) {
    var options = new ArrayList<>(args);
    options.addAll(List.of("--fleet", fleet.toString(), "--os", "debian-13"));
    try (var services = mockConstruction(SandboxService.class)) {
      assertEquals(2, SandboxCli.execute(options.toArray(String[]::new)));
      assertTrue(services.constructed().isEmpty());
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "--profile file.yml place",
        "place --profile file.yml",
        "-f file.yml place",
        "place -f file.yml"
      })
  void explicitProfileCannotBeSilentlyIgnored(String flags) {
    reject(List.of(flags.split(" ")));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", ",", "aes,", ",aes", "aes,,avx2", "avx 2", "aes, avx2"})
  void malformedFeatureListNeverProbesHosts(String features) {
    reject(List.of("place", "--require-cpu=" + features));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"--timeout=0s", "--name=-guest", "--cpu=0", "--disk=0", "--ram=1", "--ttl=3h"})
  void invalidConstraintsNeverProbeHosts(String option) {
    reject(List.of("place", option));
  }

  @Test
  void repeatedFeatureOptionsPreserveEveryConstraint() {
    var placement =
        new SandboxPlacement(
            new SandboxCli(), new SandboxCli.Shape(), List.of("avx2,aes", "ssse3"), null);
    assertEquals(List.of("avx2", "aes", "ssse3"), placement.features());
    assertTrue(
        new SandboxPlacement(new SandboxCli(), new SandboxCli.Shape(), null, null)
            .features()
            .isEmpty());
  }
}
