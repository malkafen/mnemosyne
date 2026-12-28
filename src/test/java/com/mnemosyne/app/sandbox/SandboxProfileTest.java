package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mnemosyne.app.model.CpuMode;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

class SandboxProfileTest {
  private static final String MINIMAL =
      """
      host: hv.example.com
      user: deploy
      key: /keys/hv
      guestKey: /keys/guest
      owner: ci
      pool: images
      network: isolated
      ipRange: 192.0.2.10-192.0.2.11/24
      images:
        debian-13: debian.qcow2
      """;

  @TempDir Path temp;

  private SandboxProfile load(String yaml) throws IOException {
    return SandboxProfile.load(Files.writeString(temp.resolve("sandbox.yml"), yaml));
  }

  @Test
  void exampleAndMinimalProfileHaveTheSameResourcePolicy() throws IOException {
    SandboxProfile profile = load(MINIMAL);
    SandboxProfile example = SandboxProfile.load(Path.of("configs/sandbox.example.yml"));
    assertThat(profile.port()).isEqualTo(22);
    assertThat(profile.cpuMode()).isEqualTo(CpuMode.HOST_MODEL);
    assertThat(profile.gateway()).isNull();
    assertThat(profile.dns()).isEmpty();
    assertThat(example.dns()).containsExactly("192.0.2.1");
    assertThat(profile.addresses()).containsExactly("192.0.2.10/24", "192.0.2.11/24");
    assertThat(example.gateway()).isEqualTo("192.0.2.1");
    assertThat(profile.defaults()).isEqualTo(example.defaults());
    assertThat(profile.limits()).isEqualTo(example.limits());
    assertThat(profile.resolve("debian-13", null, null, null, null))
        .isEqualTo(new SandboxProfile.Specs(1, 1024, 10, Duration.ofMinutes(30)));
    assertThatThrownBy(() -> profile.images().put("other", "other.qcow2"))
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  void cpuPassthroughIsAnExplicitProfileSetting() throws IOException {
    assertThat(load(MINIMAL + "cpuMode: host-passthrough").cpuMode())
        .isEqualTo(CpuMode.HOST_PASSTHROUGH);
    assertThatThrownBy(() -> load(MINIMAL + "cpuMode: host"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("cpuMode must be host-model or host-passthrough");
  }

  @Test
  void dnsIsOptionalAndKeepsResolverOrder() throws IOException {
    assertThat(load(MINIMAL + "dns: []").dns()).isEmpty();
    var profile = load(MINIMAL + "dns: [192.0.2.3, 192.0.2.2]");
    assertThat(profile.dns()).containsExactly("192.0.2.3", "192.0.2.2");
    assertThatThrownBy(() -> profile.dns().clear())
        .isInstanceOf(UnsupportedOperationException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "null",
        "192.0.2.1",
        "[null]",
        "[192.0.2.1, 192.0.2.256]",
        "[example.com]",
        "['::1']",
        "[127.0.0.1]",
        "[224.0.0.1]",
        "[192.0.2.01]"
      })
  void rejectsInvalidResolversAtLoadTime(String dns) {
    assertThatThrownBy(() -> load(MINIMAL + "dns: " + dns))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("dns");
  }

  @Test
  void rangeCanCrossAnOctetBoundaryInOneSubnet() throws IOException {
    SandboxProfile profile =
        load(MINIMAL.replace("192.0.2.10-192.0.2.11/24", "192.0.2.255-192.0.3.1/23"));
    assertThat(profile.addresses())
        .containsExactly("192.0.2.255/23", "192.0.3.0/23", "192.0.3.1/23");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "defaults: {cpu: 0}",
        "limits: {maxCpu: 0}",
        "limits: {maxVMs: -1}",
        "limits: {maxTtl: 10s}",
        "limits: {maxDisk: 5}",
        "limits: {maxRam: 512}",
        "defaults: {disk: -1}",
        "defaults: {ram: 128}",
        "defaults: {ttl: 0s}",
        "gateway: 192.0.2.11",
        "gateway: 192.0.3.1",
        "gateway: 192.0.2.0",
        "gateway: 192.0.2.255",
        "port: 0",
        "port: 65536",
        "port: 1.5",
        "port: '22'",
        "port: null",
        "defaults: null",
        "limits: null",
        "defaults: {ram: null}",
        "limits: {maxCpu: null}",
        "limits: {maxRam: 2048, maxRam: 4096}",
        "  debian-13: another.qcow2",
        "host: second.example.com",
        "other: value",
        "defaults: {extra: 1}",
        "limits: {maxVM: 2}",
        "---\nother: value",
        "  ubuntu: null"
      })
  void invalidOrAmbiguousFieldsAreRejected(String extra) {
    assertThatThrownBy(() -> load(MINIMAL + extra + "\n"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "null", "{}", "[]", "host: [", "sandbox: {}"})
  void requiresOneFlatProfile(String yaml) {
    assertThatThrownBy(() -> load(yaml)).isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
      hv.example.com | 192.0.2.300
      hv.example.com | 192.0.2
      hv.example.com | -example
      hv.example.com | hv.example.com?command=other
      deploy | deploy@other
      /keys/hv | relative/key
      /keys/guest | /keys/private key
      /keys/guest | /keys/../other
      /keys/hv | /key;whoami
      /keys/hv | /key%h
      ci | ./../ci
      isolated | --help
      debian.qcow2 | ../../image.qcow2
      debian.qcow2 | sb-0123456789abcdef0123456789abcdef.qcow2
      debian.qcow2 | raw.img
      debian-13 | ../debian
      """)
  void rejectsUnsafeProfileStrings(String from, String to) {
    assertThatThrownBy(() -> load(MINIMAL.replace(from, to)))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "192.0.2.10-192.0.2.9/24",
        "192.0.2.10-192.0.3.10/24",
        "192.0.2.10-192.0.2.255/24",
        "192.0.2.0-192.0.2.10/24",
        "192.0.2.1-192.0.2.2/31",
        "192.0.2.1-192.0.2.2/0",
        "192.0.2.1-192.0.2.2/33",
        "192.0.2.5",
        "192.0.2.01-192.0.2.5/24",
        "192.0.2.256-192.0.2.1/24",
        "127.0.0.1-127.0.0.5/8",
        "224.0.0.1-224.0.0.2/24",
        "10.0.0.1-10.1.0.20/8",
        "example.com-example.com/24"
      })
  void rejectsUnsafeOrUnboundedAddressPools(String bad) {
    assertThatThrownBy(() -> load(MINIMAL.replace("192.0.2.10-192.0.2.11/24", bad)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ipRange");
  }

  @Test
  void overridesAreCheckedAgainstExplicitLimits() throws IOException {
    SandboxProfile profile =
        load(MINIMAL + "defaults: {disk: 12}\nlimits: {maxTtl: 1d, maxCpu: 2}");
    assertThat(profile.resolve("debian-13", 2, 4096, null, "24h"))
        .isEqualTo(new SandboxProfile.Specs(2, 4096, 12, Duration.ofDays(1)));
    assertThatThrownBy(() -> profile.resolve("debian.qcow2", 1, null, null, null))
        .hasMessageContaining("--os");
    assertThatThrownBy(() -> profile.resolve(null, 1, null, null, null))
        .hasMessageContaining("--os");
    assertThatThrownBy(() -> profile.resolve("debian-13", 3, null, null, null))
        .hasMessageContaining("--cpu");
    assertThatThrownBy(() -> profile.resolve("debian-13", 1, 4097, null, null))
        .hasMessageContaining("--ram");
    assertThatThrownBy(() -> profile.resolve("debian-13", 1, null, 41, null))
        .hasMessageContaining("--disk");
    assertThatThrownBy(() -> profile.resolve("debian-13", 1, null, null, "86401s"))
        .hasMessageContaining("--ttl");
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "0", "5", "0s", "-2d", "2m3s", "3.5h", "3w", "12345678901234567890d"})
  void rejectsInvalidTtl(String invalid) {
    assertThatThrownBy(() -> SandboxProfile.duration(invalid))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("--ttl");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "port: 'sensitive-value'",
        "unknown: sensitive-value",
        "port: [sensitive-value",
        "limits: {maxCpu: sensitive-value}",
        "gateway: sensitive-value",
        "port: 22\nport: sensitive-value"
      })
  void rejectsInvalidYamlWithoutEchoingValues(String bad) {
    assertThatThrownBy(() -> load(MINIMAL + bad))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("sensitive-value")
        .hasNoCause();
  }
}
