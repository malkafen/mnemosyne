package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.libvirt.HostConnection;
import com.mnemosyne.app.utils.XmlUtil;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

class HostCpuTest {
  private static final String CAPS =
      """
      <capabilities>
        <host><cpu><arch>x86_64</arch><model>Haswell</model><feature name='x2apic'/></cpu></host>
        <guest><arch name='x86_64'><domain type='kvm'/><feature name='guest-only'/></arch></guest>
      </capabilities>
      """;
  private static final String EXPANDED =
      """
      <cpu><model>Haswell</model><feature policy='require' name='avx2'/>
        <feature name='aes'/><feature name='x2apic'/><feature name='aes'/>
        <feature policy='disable' name='disabled'/><feature policy='optional' name='optional'/>
        <other><feature name='nested'/></other>
      </cpu>
      """;
  private final HostConnection host = mock(HostConnection.class);

  @Test
  void mergesExplicitAndModelFeaturesOnTheSelectedConnection() throws Exception {
    when(host.expandCpu(anyString())).thenReturn(EXPANDED);
    assertEquals(
        List.of("aes", "avx2", "x2apic"), List.copyOf(HostCpu.features(host, XmlUtil.parse(CAPS))));
    var cpu = ArgumentCaptor.forClass(String.class);
    verify(host).expandCpu(cpu.capture());
    assertEquals("cpu", XmlUtil.parse(cpu.getValue()).getDocumentElement().getTagName());
    assertTrue(cpu.getValue().contains("Haswell"));
    assertFalse(cpu.getValue().contains("guest"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"disable", "forbid"})
  void explicitExclusionsWinOverInheritedFlags(String policy) throws Exception {
    when(host.getCapabilities())
        .thenReturn(CAPS.replace("</cpu>", "<feature name='avx2' policy='" + policy + "'/></cpu>"));
    when(host.expandCpu(anyString())).thenReturn(EXPANDED);
    assertThrows(
        IllegalStateException.class, () -> HostCapacity.checkCapabilities(host, List.of("avx2")));
  }

  @Test
  void rechecksExpansionAndFallsBackToExplicitFeaturesOnly() throws Exception {
    when(host.getCapabilities()).thenReturn(CAPS);
    when(host.expandCpu(anyString())).thenReturn(EXPANDED, (String) null);
    HostCapacity.checkCapabilities(host, List.of("avx2", "aes", "x2apic"));
    assertThrows(
        IllegalStateException.class, () -> HostCapacity.checkCapabilities(host, List.of("avx2")));
    HostCapacity.checkCapabilities(host, List.of("x2apic"));
  }

  @Test
  void skipsExpansionWithoutRequirementsOrModel() throws Exception {
    when(host.getCapabilities()).thenReturn(CAPS, CAPS.replace("<model>Haswell</model>", ""));
    HostCapacity.checkCapabilities(host, List.of());
    HostCapacity.checkCapabilities(host, List.of("x2apic"));
    verify(host, never()).expandCpu(anyString());
  }
}
