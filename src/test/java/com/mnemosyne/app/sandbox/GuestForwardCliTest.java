package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Timeout(15)
class GuestForwardCliTest {
  private static final String ID = SandboxCliTest.L.id();

  private Lease lease(long seconds) {
    long now = Instant.now().getEpochSecond();
    return new Lease(
        ID,
        "ci",
        "job",
        "images",
        "lab-net",
        "debian-13",
        "192.0.2.10/24",
        1,
        1024,
        10,
        now - 60,
        now + seconds,
        null);
  }

  private int forward(String... options) {
    var args =
        new ArrayList<>(
            List.of(
                "-f",
                SandboxCliTest.FILE,
                "forward",
                ID,
                "--guest-port",
                "65535",
                "--timeout",
                "60s"));
    args.addAll(List.of(options));
    return SandboxCli.execute(args.toArray(String[]::new));
  }

  @ParameterizedTest
  @CsvSource({"65535,120", "1,30"})
  void resolvesLocalPortAndBoundsTheTunnelByBothDeadlines(int local, int seconds) throws Exception {
    var lease = lease(seconds);
    var args = new ArrayList<Object>();
    try (var hypervisor = mockStatic(Hypervisor.class);
        var stores =
            mockConstruction(
                SandboxStore.class,
                (store, context) -> when(store.runningGuest(ID)).thenReturn(lease));
        var tunnels =
            mockConstruction(
                GuestForward.class, (tunnel, context) -> args.addAll(context.arguments()))) {
      var connection = SandboxCliTest.connect(hypervisor);
      assertThat(local == 65535 ? forward() : forward("--local-port", "1")).isZero();
      assertThat(args).containsExactly(ID, local, 65535);
      var duration = org.mockito.ArgumentCaptor.forClass(Duration.class);
      verify(tunnels.constructed().get(0))
          .run(
              argThat(guest -> ID.equals(guest.id()) && lease.ip().equals(guest.ip())),
              duration.capture());
      if (seconds == 120) assertThat(duration.getValue()).isEqualTo(Duration.ofSeconds(60));
      else
        assertThat(duration.getValue())
            .isPositive()
            .isLessThanOrEqualTo(Duration.ofSeconds(seconds));
      verify(connection).close();
    }
  }

  @Test
  void refusesALeaseThatExpiredSinceLookup() throws Exception {
    try (var hypervisor = mockStatic(Hypervisor.class);
        var stores =
            mockConstruction(
                SandboxStore.class,
                (store, context) -> when(store.runningGuest(ID)).thenReturn(lease(-1)));
        var tunnels = mockConstruction(GuestForward.class)) {
      var connection = SandboxCliTest.connect(hypervisor);
      assertThat(forward()).isEqualTo(1);
      verifyNoInteractions(tunnels.constructed().get(0));
      verify(connection).close();
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"exit 125", "echo unexpected; read line"})
  void removesControlSocketBeforeReturningFromFailedHandshake(String failure, @TempDir Path dir)
      throws Exception {
    var executable =
        Files.writeString(
            dir.resolve("master"),
            """
        #!/bin/sh
        echo "$3" > "$0.socket"
        : > "$3"
        """
                + failure
                + "\n");
    assertThat(executable.toFile().setExecutable(true)).isTrue();
    var guest = mock(Guest.class);
    when(guest.id()).thenReturn(ID);
    when(guest.ip()).thenReturn("192.0.2.10");
    when(guest.pinnedCommand(anyList()))
        .thenReturn(new ArrayList<>(List.of(executable.toString())));
    var tunnel = new GuestForward(ID, 8080, 80);
    assertThatThrownBy(() -> tunnel.run(guest, Duration.ofSeconds(5)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining(failure.startsWith("exit") ? "exit 125" : "identity response");
    var socket = Path.of(Files.readString(dir.resolve("master.socket")).strip());
    assertThat(socket.getParent()).doesNotExist();
  }
}
