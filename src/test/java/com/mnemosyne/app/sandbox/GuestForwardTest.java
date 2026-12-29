package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(12)
class GuestForwardTest {
  private final String id = SandboxCliTest.L.id();
  private final GuestForward forward = new GuestForward(id, 9090, 80);
  @TempDir Path temp;

  private Guest guest() {
    return new Guest(
        "hv.example.com", 2202, "deploy", "/keys/hv", "/keys/guest", "192.0.2.10", id, temp, null);
  }

  @Test
  void bindsOnlyLoopbackAndRetainsAllSshIdentityChecks() throws Exception {
    Path socket = temp.resolve("control");
    assertThatThrownBy(() -> forward.master(guest(), socket))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("host key");
    Files.writeString(temp.resolve(id + ".known_hosts"), "pin");
    var master = forward.master(guest(), socket);
    assertThat(master)
        .containsSubsequence("-M", "-S", socket.toString())
        .contains("-oHostKeyAlias=" + id, "-oStrictHostKeyChecking=yes", "admin@192.0.2.10")
        .doesNotContain("-L", "-g");
    assertThat(master)
        .anySatisfy(
            s ->
                assertThat(s)
                    .startsWith("-oProxyCommand=ssh ")
                    .contains("-W 192.0.2.10:22 deploy@hv.example.com"));
    assertThat(master.get(master.size() - 1)).contains("/etc/mnemosyne-id", id, "echo " + id);
    var request = forward.request(guest(), socket);
    assertThat(request)
        .contains("-oProxyCommand=false", "-oExitOnForwardFailure=yes")
        .containsSubsequence(
            "-S",
            socket.toString(),
            "-O",
            "forward",
            "-L",
            "127.0.0.1:9090:127.0.0.1:80",
            "admin@192.0.2.10");
  }

  private long deadline(long millis) {
    return System.nanoTime() + Duration.ofMillis(millis).toNanos();
  }

  @Test
  void waitsForIdentityBeforeOpeningAndClosesAtDeadline() throws Exception {
    var pid = temp.resolve("pid");
    var done = temp.resolve("forwarded");
    var master =
        List.of(
            "sh", "-c", "echo $$ > \"$1\"; echo " + id + "; read line", "master", pid.toString());
    assertThat(forward.serve(master, List.of("touch", done.toString()), deadline(750))).isZero();
    assertThat(done).exists();
    assertThat(ProcessHandle.of(Long.parseLong(Files.readString(pid).trim()))).isEmpty();
  }

  @Test
  void refusesWrongIdentityAndSetupTimeoutWithoutBinding() {
    var done = temp.resolve("forwarded");
    var request = List.of("touch", done.toString());
    assertThatThrownBy(
            () -> forward.serve(List.of("sh", "-c", "exit 125"), request, deadline(2000)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("ID check failed");
    assertThatThrownBy(() -> forward.serve(List.of("sleep", "30"), request, deadline(150)))
        .isInstanceOf(TimeoutException.class);
    assertThat(done).doesNotExist();
  }

  @Test
  void reportsBindingFailureAndUnexpectedDisconnect() {
    assertThatThrownBy(
            () ->
                forward.serve(
                    List.of("sh", "-c", "echo " + id + "; read line"),
                    List.of("false"),
                    deadline(2000)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("--local-port 9090");
    assertThatThrownBy(
            () ->
                forward.serve(
                    List.of("sh", "-c", "echo " + id + "; sleep 0.4"),
                    List.of("true"),
                    deadline(2500)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("disconnected");
  }

  @Test
  void refusesInconsistentIdentityBeforeReadingThePin() {
    var other = new GuestForward("sb-" + "a".repeat(32), 1, 65535);
    assertThatThrownBy(() -> other.master(guest(), temp.resolve("control")))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ID");
  }

  @Test
  void requiresTheEntireIdentityLineBeforeForwarding() {
    var done = temp.resolve("forwarded");
    var request = List.of("touch", done.toString());
    for (var answer : List.of(id + "extra", "wrong", id.substring(0, 10))) {
      var master = List.of("sh", "-c", "echo " + answer + "; read line");
      assertThatThrownBy(() -> forward.serve(master, request, deadline(2000)))
          .isInstanceOf(IOException.class)
          .hasMessageContaining("identity");
    }
    assertThat(done).doesNotExist();
  }

  @Test
  void expiredLeaseCannotStartTheSshClient() {
    var marker = temp.resolve("started");
    assertThatThrownBy(
            () -> forward.serve(List.of("touch", marker.toString()), List.of("true"), deadline(-1)))
        .isInstanceOf(TimeoutException.class);
    assertThat(marker).doesNotExist();
  }

  @Test
  void hungForwardRequestTerminatesBothSshClientsAtTheDeadline() throws Exception {
    var master =
        List.of(
            "sh",
            "-c",
            "echo $$ > \"$1\"; echo " + id + "; read line",
            "master",
            temp.resolve("master").toString());
    var request =
        List.of(
            "sh",
            "-c",
            "echo $$ > \"$1\"; exec sleep 30",
            "request",
            temp.resolve("request").toString());
    assertThatThrownBy(() -> forward.serve(master, request, deadline(1000)))
        .isInstanceOf(TimeoutException.class);
    for (var name : List.of("master", "request"))
      assertThat(ProcessHandle.of(Long.parseLong(Files.readString(temp.resolve(name)).trim())))
          .isEmpty();
  }

  @Test
  void invalidGuestOrPortDoesNotConnect() {
    try (var services = mockConstruction(SandboxService.class)) {
      for (String args :
          List.of(
              id,
              id + " --guest-port 0",
              id + " --guest-port 8080 --local-port 65536",
              id + " --guest-port 80 --local-port 0.0.0.0:80",
              "unknown --guest-port 22"))
        assertThat(
                SandboxCli.execute(("-f " + SandboxCliTest.FILE + " forward " + args).split(" ")))
            .isEqualTo(2);
      assertThat(services.constructed()).isEmpty();
    }
  }
}
