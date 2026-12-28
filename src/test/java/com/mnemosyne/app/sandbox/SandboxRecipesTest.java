package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SandboxRecipesTest {
  @TempDir Path bin;

  @BeforeEach
  void isolateGuestCommands() throws Exception {
    var stub =
        Files.writeString(
            bin.resolve("fake-tool"),
            """
        #!/bin/sh
        echo "${0##*/} $*" >> "$LOG"
        case "${0##*/} $*" in
          "sudo -n apt-get update --error-on=any") exit "$UPDATE" ;;
          "sudo -n env DEBIAN_FRONTEND=noninteractive apt-get install "*) exit "$INSTALL" ;;
          "javac -version") echo "javac 21.0.1" >&2 ;;
        esac
        """);
    assertThat(stub.toFile().setExecutable(true)).isTrue();
    for (String tool : "sudo adb java javac mvn python3 go node npm docker".split(" "))
      Files.createSymbolicLink(bin.resolve(tool), stub);
    Files.createSymbolicLink(bin.resolve("grep"), Path.of("/usr/bin/grep"));
  }

  private int run(String recipe, int update, int install) throws Exception {
    var script =
        SandboxEnvironment.load(recipe).script().replace("/usr/lib/android-sdk", "\"$SDK\"");
    var builder = new ProcessBuilder("/bin/sh", "-ec", script);
    builder.environment().put("SDK", bin.toString());
    builder.environment().put("PATH", bin.toString());
    builder.environment().put("LOG", bin.resolve("log").toString());
    builder.environment().put("UPDATE", Integer.toString(update));
    builder.environment().put("INSTALL", Integer.toString(install));
    var child = builder.start();
    child.getOutputStream().close();
    return child.waitFor();
  }

  @ParameterizedTest
  @CsvSource({
    "java-21,openjdk-21-jdk-headless,mvn --version",
    "python,python3-venv,python3 -m pip --version",
    "android,android-sdk,javac -version",
    "docker,docker.io,docker compose version",
    "golang,golang-go,go version",
    "nodejs,nodejs,npm --version"
  })
  void installsThenChecksTheRequestedTool(String name, String pkg, String probe) throws Exception {
    assertThat(run(name, 0, 0)).isZero();
    assertThat(Files.readString(bin.resolve("log")))
        .containsSubsequence(
            "sudo -n apt-get update --error-on=any",
            "sudo -n env DEBIAN_FRONTEND=noninteractive apt-get install",
            pkg,
            probe);
  }

  @ParameterizedTest
  @ValueSource(strings = {"java-21", "python", "android", "docker", "golang", "nodejs"})
  void packageFailuresStopBeforeToolChecks(String name) throws Exception {
    assertThat(run(name, 37, 0)).isEqualTo(37);
    assertThat(Files.readAllLines(bin.resolve("log"))).hasSize(1);
    assertThat(run(name, 0, 45)).isEqualTo(45);
    assertThat(Files.readAllLines(bin.resolve("log"))).hasSize(3);
  }
}
