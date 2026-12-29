package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

@Timeout(10)
class RestoreClockTest {
  private static final String ID = "sb-" + "ab".repeat(16);
  private static final Duration TIMEOUT = Duration.ofSeconds(4);
  @TempDir Path state;
  private Guest guest;

  @BeforeEach
  void setup() throws Exception {
    guest =
        new Guest(
            "hv.example.com",
            22,
            "deploy",
            "/keys/host",
            "/keys/guest",
            "192.0.2.100",
            ID,
            state,
            null);
    Files.writeString(state.resolve(ID + ".known_hosts"), "pin");
    stub("cloud-init", "test \"$*\" = 'status --wait'");
    stub("sudo", "test \"$1\" = -n || exit 1; exec /bin/sh -c \"$4\"");
    stub("date", "test \"$1 $2\" = '-u -s' || exit 1; echo \"$3\" > \"$state/clock\"");
  }

  private void stub(String name, String body) throws Exception {
    var file = Files.writeString(state.resolve(name), "#!/bin/sh\n" + body + "\n");
    assertThat(file.toFile().setExecutable(true)).isTrue();
  }

  private List<String> probe(String id) throws Exception {
    var probe = guest.restoreProbe();
    assertThat(probe).contains("-oStrictHostKeyChecking=yes", "-oHostKeyAlias=" + ID);
    String script =
        "export state=$1 PATH=$1; guest_id=$2; cat() { echo \"$guest_id\"; }; "
            + probe.get(probe.size() - 1);
    return List.of("/bin/sh", "-c", script, "probe", state.toString(), id);
  }

  @Test
  void timeIsSampledAfterTheGuestIsReady() throws Exception {
    stub("sudo", "/bin/sleep 0.3; echo ready > \"$state/ready\"; exec /bin/sh -c \"$4\"");
    GuestProcess.RESTORE.waitForProbe(probe(ID), TIMEOUT);
    String stamp = Files.readString(state.resolve("clock")).strip();
    assertThat(stamp).startsWith("@");
    long millis = new BigDecimal(stamp.substring(1)).movePointRight(3).longValue();
    assertThat(millis)
        .isBetween(
            Files.getLastModifiedTime(state.resolve("ready")).toMillis() - 50,
            System.currentTimeMillis());
  }

  @Test
  void retriesTransportErrorsBeforeTheClockRequest() throws Exception {
    stub("cloud-init", "test -f \"$state/retry\" || { echo retry > \"$state/retry\"; exit 255; }");
    GuestProcess.RESTORE.waitForProbe(probe(ID), TIMEOUT);
    assertThat(state.resolve("clock")).exists();
  }

  @Test
  void requiresTheExistingPin() throws Exception {
    guest.forget();
    assertThatThrownBy(guest::restoreProbe)
        .isInstanceOf(IOException.class)
        .hasMessageContaining("host key");
  }

  @Test
  void checksCloudInitAndGuestIdentityBeforeSettingTime() throws Exception {
    assertThatThrownBy(() -> GuestProcess.RESTORE.waitForProbe(probe("wrong"), TIMEOUT))
        .isInstanceOf(IOException.class);
    stub("cloud-init", "exit 2");
    assertThatThrownBy(() -> GuestProcess.RESTORE.waitForProbe(probe(ID), TIMEOUT))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("exit 2");
    assertThat(state.resolve("clock")).doesNotExist();
  }

  @Test
  void refusesToReportReadyWithoutClockSync() throws Exception {
    stub("date", "exit 3");
    assertThatThrownBy(() -> GuestProcess.RESTORE.waitForProbe(probe(ID), TIMEOUT))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("clock sync")
        .hasMessageContaining("exit 3");
    assertThatThrownBy(() -> GuestProcess.RESTORE.waitForProbe(List.of("true"), TIMEOUT))
        .isInstanceOf(IOException.class);
    assertThatThrownBy(
            () -> GuestProcess.RESTORE.waitForProbe(List.of("sleep", "4"), Duration.ofMillis(100)))
        .isInstanceOf(TimeoutException.class);
  }
}
