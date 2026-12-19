package com.mnemosyne.app.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

public class SandboxTest {

  private static final String HEX = "0123456789abcdef0123456789abcdef";

  @Test
  void reservedName_matchesOnlyTheWholeSandboxPattern() {
    assertThat(Sandbox.reservedName("sb-" + HEX)).isTrue();
    assertThat(Sandbox.reservedName("sb-" + HEX.toUpperCase())).isFalse();
    assertThat(Sandbox.reservedName("sb-" + HEX + ".qcow2")).isFalse();
    assertThat(Sandbox.reservedName("web-01")).isFalse();
    assertThat(Sandbox.reservedName(null)).isFalse();
  }

  @Test
  void reservedVolume_matchesTheDiskAndTheSeedIsoOnly() {
    assertThat(Sandbox.reservedVolume("sb-" + HEX + ".qcow2")).isTrue();
    assertThat(Sandbox.reservedVolume("sb-" + HEX + "-seed.iso")).isTrue();
    assertThat(Sandbox.reservedVolume("sb-" + HEX)).isFalse();
    assertThat(Sandbox.reservedVolume("sb-" + HEX + "-data.qcow2")).isFalse();
    assertThat(Sandbox.reservedVolume("sb-" + HEX + ".iso")).isFalse();
    assertThat(Sandbox.reservedVolume(null)).isFalse();
  }
}
