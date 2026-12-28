package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;

import java.nio.file.*;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GuestDiagnosticsTest {
  @TempDir Path dir;

  @ParameterizedTest
  @ValueSource(strings = {"svm", "vmx"})
  void acceptsEitherVirtualizationFlagOnlyWithAnAccessibleDevice(String flag) {
    var response = "ready\ndns\nskipped\nkvm\ncpu avx2\t" + flag + "  avx2\n";
    var report = GuestDiagnostics.parse(response, false);
    assertThat(report.get("guest.nested").status()).isEqualTo("ok");
    assertThat(report.get("guest.cpu").message()).isEqualTo("avx2 " + flag);
    for (var missing :
        List.of(response.replace(flag, ""), response.replace("kvm", "unavailable"))) {
      assertThat(GuestDiagnostics.parse(missing, false).get("guest.nested").status())
          .isEqualTo("warning");
    }
  }

  @Test
  void flagsMayBeUnavailableButMalformedResponsesMustFail() {
    var response = "ready\ndns\nskipped\nkvm\ncpu \n";
    var report = GuestDiagnostics.parse(response, false);
    assertThat(report.get("guest.cpu").status()).isEqualTo("skipped");
    assertThat(report.get("guest.nested").status()).isEqualTo("warning");
    for (var malformed :
        List.of(
            response + "extra",
            response.replace("skipped", "resolved"),
            response.replace("cpu ", "cpu unexpected/flags"),
            response.replace("dns", "unknown"),
            response.replace("ready", ""),
            response.replace("kvm", "maybe"))) {
      assertThatThrownBy(() -> GuestDiagnostics.parse(malformed, false))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() -> GuestDiagnostics.parse(response, true))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void runsShellProbeWithLocalStandInsAndOnlyResolvesAnExplicitName() throws Exception {
    var cloud = Files.writeString(dir.resolve("cloud-init"), "#!/bin/sh\necho 'status: done'\n");
    assertThat(cloud.toFile().setExecutable(true)).isTrue();
    var getent =
        Files.writeString(
            dir.resolve("getent"),
            """
        #!/bin/sh
        echo "$@" > lookup
        """);
    assertThat(getent.toFile().setExecutable(true)).isTrue();
    for (var name : List.of("", "service.example.com")) {
      var args = GuestDiagnostics.command(name.isEmpty() ? null : name);
      var script = "grep() { return 0; }\nawk() { echo 'vmx avx2'; }\n" + args.get(2);
      var process =
          new ProcessBuilder("/bin/sh", "-c", script, "doctor", args.get(4))
              .directory(dir.toFile());
      process.environment().put("PATH", dir.toString());
      var probe = process.start();
      assertThat(probe.waitFor()).isZero();
      var report =
          GuestDiagnostics.parse(
              new String(probe.getInputStream().readAllBytes()), !name.isEmpty());
      assertThat(report.get("guest.cloudInit").status()).isEqualTo("ok");
      assertThat(report.get("guest.resolve").status()).isEqualTo(name.isEmpty() ? "skipped" : "ok");
      assertThat(report.get("guest.cpu").message()).isEqualTo("avx2 vmx");
      if (name.isEmpty()) assertThat(dir.resolve("lookup")).doesNotExist();
      else assertThat(Files.readString(dir.resolve("lookup"))).isEqualTo("ahostsv4 " + name + "\n");
    }
  }

  @Test
  void distinguishesWarningsFromRequestedFailuresAndRejectsInvalidOutput() {
    var report = GuestDiagnostics.parse("pending\nmissing\nfailed\nunavailable\ncpu vmx\n", true);
    for (var name : List.of("guest.cloudInit", "guest.resolve"))
      assertThat(report.get(name).status()).isEqualTo("failed");
    for (var name : List.of("guest.dns", "guest.nested"))
      assertThat(report.get(name).status()).isEqualTo("warning");
    assertThatThrownBy(() -> GuestDiagnostics.parse("noise\n", false))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
