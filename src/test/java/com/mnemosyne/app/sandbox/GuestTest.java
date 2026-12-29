package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(10)
class GuestTest {
  private static final String ID = "sb-" + "af".repeat(16);
  private static final Duration TIMEOUT = Duration.ofSeconds(3);
  @TempDir Path state;

  private Guest guest() {
    return new Guest(
        "hv.example.com",
        2202,
        "deploy",
        "/keys/host",
        "/keys/guest",
        "192.0.2.100",
        ID,
        state,
        null);
  }

  @Test
  void firstContactPinsByIdAndOnlyTheGuestUsesTofu() {
    var guest = guest();
    assertThat(guest.ssh(state.resolve("provisional")))
        .contains(
            "-oStrictHostKeyChecking=accept-new",
            "-oHostKeyAlias=" + ID,
            "-oUserKnownHostsFile=" + state.resolve("provisional"),
            "-oGlobalKnownHostsFile=/dev/null",
            "-oBatchMode=yes",
            "/keys/guest");
    assertThat(guest.ssh(state.resolve(ID + ".known_hosts")))
        .contains("-oStrictHostKeyChecking=yes")
        .doesNotContain("-oStrictHostKeyChecking=accept-new");
    assertThat(guest.ssh(state.resolve("provisional")))
        .anySatisfy(
            option ->
                assertThat(option)
                    .startsWith("-oProxyCommand=ssh ")
                    .contains(
                        "-o StrictHostKeyChecking=yes",
                        "-i /keys/host -p 2202 -W 192.0.2.100:22 deploy@hv.example.com"));
  }

  @Test
  void publishesThePinOnlyAfterSuccessfulReadiness() throws Exception {
    var guest = guest();
    Path pin = state.resolve(ID + ".known_hosts");
    assertThatThrownBy(
            () ->
                guest.awaitReady(
                    TIMEOUT,
                    file ->
                        List.of(
                            "sh", "-c", "echo wrong > \"$1\"; exit 1", "probe", file.toString())))
        .isInstanceOf(IOException.class);
    assertThat(state).isEmptyDirectory();
    guest.awaitReady(
        TIMEOUT, file -> List.of("sh", "-c", "echo right > \"$1\"", "probe", file.toString()));
    assertThat(pin).hasContent("right");
    assertThatThrownBy(() -> guest.awaitReady(TIMEOUT, file -> List.of("false")))
        .isInstanceOf(IOException.class);
    assertThat(pin).hasContent("right");
  }

  @Test
  void rejectsSymlinksInUploadsAndInThePinStore() throws Exception {
    Path dir = Files.createDirectory(state.resolve("src"));
    Path regular = Files.writeString(dir.resolve("file"), "ok");
    Guest.verifyUpload(dir);
    Files.createSymbolicLink(dir.resolve("link"), regular);
    assertThatThrownBy(() -> Guest.verifyUpload(dir)).isInstanceOf(IOException.class);
    Files.createSymbolicLink(state.resolve(ID + ".known_hosts"), regular);
    assertThatThrownBy(() -> guest().forget()).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> guest().copy("a", "b", TIMEOUT)).isInstanceOf(IOException.class);
    assertThat(regular).hasContent("ok");
  }

  @Test
  void preservesArgumentsIncludingEmptyAndShellMetacharacters() throws Exception {
    String argument = "quoted ' \" ;\n$HOME $(false) \\ *";
    String command = guest().remoteCommand(List.of("printf", "<%s>", argument, "", "-x"));
    var process = new ProcessBuilder("sh", "-c", "cat() { echo " + ID + "; }; " + command).start();
    assertThat(process.waitFor()).isZero();
    assertThat(new String(process.getInputStream().readAllBytes()))
        .isEqualTo("<" + argument + "><><-x>");
    assertThatThrownBy(() -> guest().remoteCommand(List.of()))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void staleIdentityNeverExecutesThePayload() throws Exception {
    String command = guest().remoteCommand(List.of("true"));
    assertThat(
            GuestProcess.PROBE.run(
                List.of("sh", "-c", "cat() { echo wrong; }; " + command), TIMEOUT))
        .isEqualTo(125);
  }

  @Test
  void scpAcceptsOnlyALocalSourceAndOnePinnedDestination() {
    assertThat(guest().upload("other:dir", "/tmp/dest file"))
        .startsWith("scp", "-r", "-B")
        .contains("-oStrictHostKeyChecking=yes", "-oHostKeyAlias=" + ID)
        .endsWith(
            "--",
            Path.of("other:dir").toAbsolutePath().toString(),
            "admin@192.0.2.100:/tmp/dest file");
  }

  @Test
  void refusesMissingPinBeforeStartingSshOrScp() throws Exception {
    Path pin = Files.writeString(state.resolve(ID + ".known_hosts"), "pin");
    Path unrelated = Files.writeString(state.resolve("unrelated"), "must stay");
    var guest = guest();
    guest.forget();
    guest.forget();
    assertThat(pin).doesNotExist();
    assertThat(unrelated).hasContent("must stay");
    assertThatThrownBy(() -> guest.exec(List.of("true"), TIMEOUT))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("host key");
    assertThatThrownBy(() -> guest.copy("a", "b", TIMEOUT))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("host key");
  }

  @Test
  void rejectsUnsafeSshArguments() {
    for (String key : List.of("/keys/;id", "/keys/$(id)", "/keys/%h", "relative")) {
      assertThatThrownBy(
              () ->
                  new Guest(
                      "hv.example.com",
                      22,
                      "deploy",
                      key,
                      "/keys/guest",
                      "192.0.2.10",
                      ID,
                      state,
                      null))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(
            () ->
                new Guest(
                    "hv.example.com",
                    22,
                    "deploy",
                    "/keys/host",
                    "/keys/guest",
                    "192.0.2.10",
                    "../bad",
                    state,
                    null))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(
            () ->
                new Guest(
                    "hv.example.com",
                    22,
                    "deploy",
                    "/keys/host",
                    "/keys/guest",
                    "192.0.2.256",
                    ID,
                    state,
                    null))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void retriesTransportButFailsImmediatelyOnGuestError() throws Exception {
    var marker = state.resolve("retry");
    GuestProcess.PROBE.waitForProbe(
        List.of(
            "sh",
            "-c",
            "test -f \"$1\" || { touch \"$1\"; exit 255; }",
            "probe",
            marker.toString()),
        TIMEOUT);
    assertThat(marker).exists();
    assertThatThrownBy(
            () -> GuestProcess.PROBE.waitForProbe(List.of("sh", "-c", "exit 2"), TIMEOUT))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("exit 2");
    assertThatThrownBy(
            () ->
                GuestProcess.PROBE.waitForProbe(
                    List.of("sh", "-c", "exit 255"), Duration.ofMillis(100)))
        .isInstanceOf(TimeoutException.class);
  }

  @Test
  void returnsExitStatusAndNeverConsumesStdinForReadiness() throws Exception {
    assertThat(GuestProcess.STREAM.run(List.of("sh", "-c", "exit 42"), TIMEOUT)).isEqualTo(42);
    assertThat(GuestProcess.PROBE.run(List.of("cat"), TIMEOUT)).isZero();
    assertThatThrownBy(() -> GuestProcess.PROBE.run(List.of("does-not-exist"), Duration.ZERO))
        .isInstanceOf(TimeoutException.class);
  }

  @Test
  void terminatesTheProxyChildAtTimeout() throws Exception {
    Path leaked = state.resolve("leaked");
    var script = List.of("sh", "-c", "(sleep 1; touch \"$1\") & wait", "probe", leaked.toString());
    assertThatThrownBy(() -> GuestProcess.PROBE.run(script, Duration.ofMillis(250)))
        .isInstanceOf(TimeoutException.class);
    Thread.sleep(1100);
    assertThat(leaked).doesNotExist();
  }
}
