package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.yaml.snakeyaml.Yaml;

class SeedTest {
  private static final String ID = "sb-0123456789abcdef0123456789abcdef";
  private static final String KEY = "ssh-ed25519 AQID example";
  private static final String CIDR = "192.0.2.24/24";

  @Test
  void seedUsesOnlyThePublicKeyAndAnExplicitNetworkIdentity() {
    Seed seed = new Seed(ID, CIDR, "192.0.2.1", List.of(), KEY);
    assertThat(seed.userData())
        .contains("ssh-ed25519 AQID", ID, "/etc/mnemosyne-id", "NOPASSWD")
        .doesNotContain("example", "package_upgrade", "reboot", "phone_home");
    assertThat(seed.networkConfig()).contains("02:01:23:45:67:89", CIDR, "gateway4: 192.0.2.1");
    assertThat(seed.networkConfig()).doesNotContain("nameservers");
    assertThat(new Seed(ID, CIDR, null, List.of(), KEY).networkConfig())
        .doesNotContain("gateway4", "nameservers");
    new Yaml().load(seed.userData());
    new Yaml().load(seed.networkConfig());
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Seed(ID, CIDR, null, List.of("192.0.2.2\n"), KEY));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Seed(ID, CIDR, null, List.of(), "private data"));
    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Seed("../x", CIDR, null, List.of(), KEY));
  }

  @Test
  void seedGrantsTheGuestAccountKvmGroupAccessWithoutChangingDevicePermissions() {
    var seed = new Seed(ID, CIDR, null, List.of(), KEY);
    Map<String, Object> config = new Yaml().load(seed.userData());
    assertThat(config).doesNotContainKey("groups");
    var users = (List<?>) config.get("users");
    assertThat(users).hasSize(1);
    var admin = (Map<?, ?>) users.get(0);
    assertThat(admin.get("name")).isEqualTo("admin");
    assertThat(config.get("runcmd"))
        .isEqualTo(List.of("if getent group kvm >/dev/null; then usermod -aG kvm admin; fi"));
    assertThat(admin.get("lock_passwd")).isEqualTo(true);
    assertThat(config.get("ssh_pwauth")).isEqualTo(false);
    assertThat(config.get("disable_root")).isEqualTo(true);
    assertThat(seed.userData()).doesNotContain("chmod", "chown", "groupadd");
  }

  @ParameterizedTest
  @CsvSource({"0,0,true", "2,0,false", "0,7,true"})
  void guestSetupSkipsMissingGroupsAndPropagatesMembershipFailures(
      int lookup, int add, boolean present) throws Exception {
    var seed = new Seed(ID, CIDR, null, List.of(), KEY);
    Map<String, Object> config = new Yaml().load(seed.userData());
    String command = (String) ((List<?>) config.get("runcmd")).get(0);
    String functions =
        """
        getent() { test "$*" = 'group kvm' || exit 9; return %d; }
        usermod() { echo "$*"; return %d; }
        """
            .formatted(lookup, add);
    var shell = new ProcessBuilder("/bin/sh", "-c", functions + command).start();
    assertThat(shell.waitFor()).isEqualTo(add);
    assertThat(new String(shell.getInputStream().readAllBytes(), StandardCharsets.UTF_8))
        .isEqualTo(present ? "-aG kvm admin\n" : "");
  }

  @Test
  void seedConfiguresResolversOnTheStaticGuestInterface() {
    var dns = List.of("192.0.2.3", "192.0.2.2");
    Seed seed = new Seed(ID, CIDR, "192.0.2.1", dns, KEY);
    Map<String, Object> config = new Yaml().load(seed.networkConfig());
    var ethernet = (Map<?, ?>) config.get("ethernets");
    var vif = (Map<?, ?>) ethernet.get("vif0");
    assertThat(vif.get("nameservers")).isEqualTo(Map.of("addresses", dns));
    assertThat(vif.get("gateway4")).isEqualTo("192.0.2.1");
    assertThat(vif.get("addresses")).isEqualTo(List.of(CIDR));
  }

  @Test
  void producesALabelledNoCloudImageWhenGenisoimageIsInstalled() throws Exception {
    Assumptions.assumeTrue(Files.isExecutable(Path.of("/usr/bin/genisoimage")));
    byte[] iso = new Seed(ID, CIDR, null, List.of("192.0.2.53"), KEY).iso();
    assertThat(new String(iso, StandardCharsets.ISO_8859_1))
        .contains("CD001", "cidata", "meta-data", "network-config", "user-data", ID, CIDR)
        .contains("nameservers", "192.0.2.53", "usermod -aG kvm admin");
  }
}
