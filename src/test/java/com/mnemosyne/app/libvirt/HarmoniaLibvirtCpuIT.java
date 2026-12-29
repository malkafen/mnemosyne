package com.mnemosyne.app.libvirt;

import static org.assertj.core.api.Assertions.assertThat;

import com.mnemosyne.app.model.CpuMode;
import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.utils.XmlUtil;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.libvirt.Domain;

@DisplayName("Harmonia CPU mode scenarios")
public class HarmoniaLibvirtCpuIT extends HarmoniaLibvirtTestSupport {

  @Test
  void cpuPassthroughCanBeEnabledAndRevertedWithoutRestartingTheGuest() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web);
    DomainState before = state(web.getName());
    assertThat(before.cpuMode()).isEqualTo("host-model");

    web.setCpuMode(CpuMode.HOST_PASSTHROUGH);
    Harmonia h = apply(inventory(web), 1);
    assertThat(h.failures()).isZero();
    assertThat(out.toString(StandardCharsets.UTF_8))
        .contains("cpuMode host-model->host-passthrough, applies after restart");
    DomainState after = state(web.getName());
    assertThat(after.cpuMode()).isEqualTo("host-passthrough");
    assertThat(after.active()).isTrue();
    Domain live = connect.domainLookupByName(web.getName());
    try {
      assertThat(XmlUtil.getShortState(live.getXMLDesc(0)).cpuMode()).isEqualTo("host-model");
    } finally {
      live.free();
    }
    assertThat(after.cpu()).isEqualTo(before.cpu());
    assertThat(after.uuid()).isEqualTo(before.uuid());
    assertThat(after.init()).isEqualTo(before.init());
    assertThat(h.plan(inventory(web), false).getToUpdate()).isEmpty();

    web.setCpuMode(null);
    assertThat(h.plan(inventory(web), false).getToUpdate()).isEmpty();
    web.setCpuMode(CpuMode.HOST_MODEL);
    assertThat(apply(inventory(web), 1).failures()).isZero();
    assertThat(state(web.getName())).isEqualTo(before);
  }

  @Test
  void nextBootUsesRequestedModeEvenWhenTheInventoryNoLongerSpecifiesIt() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web);
    String uuid = state(web.getName()).uuid();
    web.setCpuMode(CpuMode.HOST_PASSTHROUGH);
    assertThat(apply(inventory(web), 1).failures()).isZero();
    web.setCpuMode(null);
    web.setLaunch(false);
    assertThat(apply(inventory(web), 1).failures()).isZero();
    assertThat(state(web.getName()).active()).isFalse();
    web.setLaunch(true);
    assertThat(apply(inventory(web), 1).failures()).isZero();
    Domain running = connect.domainLookupByUUIDString(uuid);
    try {
      assertThat(running.isActive()).isOne();
      assertThat(XmlUtil.getShortState(running.getXMLDesc(0)).cpuMode())
          .isEqualTo("host-passthrough");
    } finally {
      running.free();
    }
  }

  @Test
  void cpuPassthroughIsAppliedAtCreation() throws Exception {
    Server web = server("web-01");
    web.setCpuMode(CpuMode.HOST_PASSTHROUGH);
    createAndInitialize(web);
    assertThat(state(web.getName()).cpuMode()).isEqualTo("host-passthrough");
  }

  @Test
  void anUpdate_changesCpuRamAutostartAndPower_inThePersistentConfig() throws Exception {
    // Arrange
    createAndInitialize(server("web-01"));
    Server wanted = server("web-01");
    wanted.setCpu(4);
    wanted.setCpuMode(CpuMode.HOST_PASSTHROUGH);
    wanted.setRam(2048);
    wanted.setAutostart(true);
    wanted.setLaunch(false);
    // Act
    Harmonia h = apply(inventory(wanted), 1);
    // Assert
    assertThat(h.failures()).isZero();
    DomainState s = state("web-01");
    assertThat(s.cpu()).isEqualTo(4);
    assertThat(s.cpuMode()).isEqualTo("host-passthrough");
    assertThat(s.ram()).isEqualTo(2048);
    assertThat(s.autostart()).isTrue();
    assertThat(s.active()).isFalse();
    // The RAM change redefines the domain; the record of what it owns must survive that.
    assertThat(s.init().isFinished()).isTrue();
    assertThat(s.reusedPaths()).containsExactly(IMAGES + "web-01.qcow2");
  }
}
