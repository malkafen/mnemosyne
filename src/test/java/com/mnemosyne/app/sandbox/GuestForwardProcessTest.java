package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(15)
class GuestForwardProcessTest {
  private static final String ID = "sb-" + "ab".repeat(16);
  @TempDir Path dir;

  public static void main(String[] args) throws Exception {
    var guest =
        new Guest(
            "hv.example.com",
            22,
            "deploy",
            "/keys/host",
            "/keys/guest",
            "192.0.2.10",
            ID,
            Path.of(args[0]),
            null);
    new GuestForward(ID, 1, 65535).run(guest, Duration.ofSeconds(30));
  }

  private Process start(String reply) throws Exception {
    Files.writeString(dir.resolve(ID + ".known_hosts"), "pin");
    var ssh =
        Files.writeString(
            dir.resolve("ssh"),
            """
        #!/bin/sh
        echo diagnostic >&2
        if [ "$1" = "-M" ]; then
          [ "$2" = "-S" ] || exit 1
          echo "$3" > socket
          : > "$3"
          echo "$$" > pid
          echo "$REPLY"
          read line
        else
          read path < socket
          [ "$6" = "-S" ] && [ "$7" = "$path" ] || exit 1
          [ "$8" = "-O" ] && [ "$9" = forward ] && [ "${10}" = "-L" ] || exit 1
          echo "${11}" > bound
        fi
        """);
    assertThat(ssh.toFile().setExecutable(true)).isTrue();
    var runner =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp",
                System.getProperty("java.class.path"),
                GuestForwardProcessTest.class.getName(),
                dir.toString())
            .directory(dir.toFile());
    runner.environment().put("PATH", dir.toString());
    runner.environment().put("REPLY", reply);
    return runner.start();
  }

  private Path socket() throws Exception {
    return Path.of(Files.readString(dir.resolve("socket")).trim());
  }

  private void assertCleanedUp() throws Exception {
    assertThat(socket().getParent()).doesNotExist();
    assertThat(ProcessHandle.of(Long.parseLong(Files.readString(dir.resolve("pid")).trim())))
        .isEmpty();
  }

  @Test
  void terminatesTheVerifiedMasterAndRemovesItsPrivateSocketOnSignal() throws Exception {
    var runner = start(ID);
    try {
      var line = runner.inputReader().readLine();
      assertThat(line).isNotNull();
      var response = new ObjectMapper().readTree(line);
      assertThat(response.get("status").asText()).isEqualTo("forwarding");
      assertThat(response.get("id").asText()).isEqualTo(ID);
      assertThat(response.get("host").asText()).isEqualTo("127.0.0.1");
      assertThat(response.get("localPort").asInt()).isEqualTo(1);
      assertThat(response.get("guestPort").asInt()).isEqualTo(65535);
      assertThat(dir.resolve("bound")).hasContent("127.0.0.1:1:127.0.0.1:65535");
      assertThat(Files.getPosixFilePermissions(socket().getParent()))
          .isEqualTo(PosixFilePermissions.fromString("rwx------"));
      runner.toHandle().destroy();
      assertThat(runner.waitFor(5, TimeUnit.SECONDS)).isTrue();
      assertCleanedUp();
    } finally {
      if (runner.isAlive()) runner.destroy();
    }
  }

  @Test
  void failedIdentityLeavesNoListenerNoSocketAndNoRawSshDiagnostics() throws Exception {
    var runner = start(ID + "extra");
    try {
      assertThat(runner.waitFor(5, TimeUnit.SECONDS)).isTrue();
      assertThat(runner.exitValue()).isNotZero();
      assertThat(new String(runner.getErrorStream().readAllBytes()))
          .doesNotContain("diagnostic")
          .contains("identity response");
      assertThat(runner.getInputStream().readAllBytes()).isEmpty();
      assertThat(dir.resolve("bound")).doesNotExist();
      assertCleanedUp();
    } finally {
      if (runner.isAlive()) runner.destroy();
    }
  }
}
