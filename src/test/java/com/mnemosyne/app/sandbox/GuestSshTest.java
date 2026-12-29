package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class GuestSshTest {
  private static final String ID = "sb-" + "a".repeat(32);
  private static final String SOCKET = "/images/" + ID + "/ssh.sock";
  private static final String HOST = "hv.example.com";
  private static final String IP = "192.0.2.10";
  @TempDir Path state;

  @ParameterizedTest
  @ValueSource(strings = {"relative", "/images/..", "/has space"})
  void rejectsInvalidSocketsBeforeCheckingTheHost(String prefix) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Guest("-bad", 0, "", "", "", IP, ID, state, prefix + SOCKET))
        .withMessage("Invalid guest SSH socket");
  }

  @ParameterizedTest
  @CsvSource({
    "-bad,22,deploy",
    "hv.example.com,22,-bad",
    "hv.example.com,0,deploy",
    "hv.example.com,65536,deploy"
  })
  void validatesTheRemoteHostBeforeTheGuestId(String host, int port, String user) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Guest(host, port, user, "", "", IP, "bad", state, null))
        .withMessage("Invalid SSH host, user or port");
  }

  @Test
  void validatesTheGuestIdBeforeTheAddress() {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Guest(HOST, 22, "deploy", "", "", "bad", "bad", state, null))
        .withMessage("Invalid sandbox ID");
  }

  @ParameterizedTest
  @ValueSource(strings = {"192.0.2", "192.0.2.256", "192.0.02.1"})
  void validatesTheAddressBeforeCheckingPaths(String ip) {
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Guest(HOST, 22, "deploy", "", "", ip, ID, state, null))
        .withMessage("Invalid guest IPv4 address");
  }

  @Test
  void localSocketSkipsOnlyTheHypervisorChecks() {
    var guest =
        new Guest(null, 0, null, null, "/keys/guest", IP, ID, state.resolve("a/.."), SOCKET);
    assertThat(guest.stateDir()).isEqualTo(state.toAbsolutePath());
    assertThat(guest.ssh(state.resolve("pending")))
        .contains("-oConnectTimeout=20", "-oProxyCommand=/usr/bin/nc -U " + SOCKET);
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Guest(null, 0, null, null, "relative", IP, ID, state, SOCKET))
        .withMessage("Use an absolute SSH path with simple characters");
    assertThatIllegalArgumentException()
        .isThrownBy(
            () -> new Guest(HOST, 0, "deploy", "/keys/hv", "/keys/guest", IP, ID, state, SOCKET))
        .withMessage("Invalid SSH host, user or port");
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 65535})
  void acceptsBoundaryPortsAndUsesTheTcpTimeout(int port) {
    var guest = new Guest(HOST, port, "deploy", "/keys/hv", "/keys/guest", IP, ID, state, null);
    assertThat(guest.ssh(state.resolve("pending")))
        .contains("-oConnectTimeout=5")
        .anySatisfy(
            option ->
                assertThat(option)
                    .contains(
                        "-o ConnectTimeout=5", "-p " + port + " -W " + IP + ":22 deploy@" + HOST));
  }
}
