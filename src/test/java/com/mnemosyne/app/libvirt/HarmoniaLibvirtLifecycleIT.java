package com.mnemosyne.app.libvirt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mnemosyne.app.model.CpuMode;
import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.Plan;
import com.mnemosyne.app.model.Preflight;
import com.mnemosyne.app.model.Server;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;

@DisplayName("Harmonia lifecycle scenarios")
public class HarmoniaLibvirtLifecycleIT extends HarmoniaLibvirtTestSupport {

  @ParameterizedTest
  @CsvSource({"true,true", "true,false", "false,true", "false,false"})
  void renamePreservesIdentityAndDisksAndConverges(boolean running, boolean launch)
      throws Exception {
    Server web = server("web-01");
    web.setAutostart(true);
    web.setExtraDisks(List.of(extraDisk("data", 5)));
    createAndInitialize(web);
    Domain original = connect.domainLookupByName("web-01");
    String uuid;
    try {
      uuid = original.getUUIDString();
      if (!running) original.destroy();
    } finally {
      original.free();
    }
    DomainState before = state("web-01");
    web.setName("renamed");
    web.setCpuMode(CpuMode.HOST_PASSTHROUGH);
    web.setCpu(3);
    web.setRam(1536);
    web.setLaunch(launch);
    Harmonia preview = new Harmonia("it", connect);
    Plan plan = preview.plan(inventory(web), false);
    plan.print("it", false, preview.preflight());
    String printed = out.toString(StandardCharsets.UTF_8);
    assertRenameWarning(printed, running, launch);
    assertThat(state("web-01").active()).isEqualTo(running);
    Harmonia h = apply(inventory(web), 1);
    assertThat(h.failures()).isZero();
    Domain renamed = connect.domainLookupByUUIDString(uuid);
    try {
      assertThat(renamed.getName()).isEqualTo("renamed");
    } finally {
      renamed.free();
    }
    DomainState after = state("renamed");
    assertThat(after.diskPaths()).isEqualTo(before.diskPaths());
    assertThat(after.ownedPaths()).isEqualTo(before.ownedPaths());
    assertThat(after.serverId()).isEqualTo(web.getId());
    assertThat(after.autostart()).isTrue();
    assertThat(after.active()).isEqualTo(launch);
    assertThat(after.cpu()).isEqualTo(3);
    assertThat(after.cpuMode()).isEqualTo("host-passthrough");
    assertThat(after.ram()).isEqualTo(1536);
    assertThat(h.plan(inventory(web), false).getToUpdate()).isEmpty();
  }

  private static void assertRenameWarning(String printed, boolean running, boolean launch) {
    if (running)
      assertThat(printed)
          .contains(
              "WARNING: Renaming will shut down this VM",
              launch ? "restart under the new name" : "remain off");
    else assertThat(printed).doesNotContain("WARNING: Renaming");
  }

  @Test
  void failedOfflineUpdateRestartsOnlyTheRenamedVm() throws Exception {
    createAndInitialize(server("web-01"));
    DomainState original = state("web-01");
    DomainOps domains = new DomainOps(connect);
    assertThatThrownBy(
            () ->
                domains.renameDomain(
                    original,
                    "renamed",
                    true,
                    pinned -> {
                      throw new IllegalStateException("offline update failed");
                    }))
        .hasMessageContaining("offline update failed");
    assertThat(state("renamed").uuid()).isEqualTo(original.uuid());
    assertThat(state("renamed").active()).isTrue();
  }

  @Test
  void aVmStartedAfterPlanningIsNotShutDownWithoutTheWarning() throws Exception {
    createAndInitialize(server("web-01"));
    DomainOps domains = new DomainOps(connect);
    DomainState expected = state("web-01").withRuntime(false, false);
    assertThatThrownBy(() -> domains.renameDomain(expected, "renamed", true, pinned -> {}))
        .hasMessageContaining("started since planning");
    assertThat(state("web-01").active()).isTrue();
  }

  @Test
  void replacementWithTheSameNameAndMetadataIsUntouched() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web);
    web.setName("renamed");
    web.setCpu(3);
    web.setRam(1536);
    web.setAutostart(true);
    Harmonia h = new Harmonia("it", connect);
    h.plan(inventory(web), false);

    Domain old = connect.domainLookupByName("web-01");
    String xml;
    try {
      xml =
          old.getXMLDesc(Domain.XMLFlags.INACTIVE)
              .replace(old.getUUIDString(), java.util.UUID.randomUUID().toString());
      old.destroy();
      old.undefine();
    } finally {
      old.free();
    }
    Domain replacement = connect.domainDefineXML(xml);
    try {
      replacement.create();
      DomainState before = state("web-01");
      h.reconcile(1);
      assertThat(h.failures()).isOne();
      assertThat(state("web-01")).isEqualTo(before);
    } finally {
      replacement.free();
    }
  }

  @Test
  void duplicateManagedIdentityBlocksPlanning() throws Exception {
    createAndInitialize(server("web-01"));
    Domain original = connect.domainLookupByName("web-01");
    try {
      String clone =
          original
              .getXMLDesc(Domain.XMLFlags.INACTIVE)
              .replace(original.getUUIDString(), java.util.UUID.randomUUID().toString())
              .replace("<name>web-01</name>", "<name>clone</name>");
      connect.domainDefineXML(clone).free();
    } finally {
      original.free();
    }
    Harmonia h = new Harmonia("it", connect);
    assertThatThrownBy(() -> h.plan(inventory(server("web-01")), false))
        .hasMessageContaining("Duplicate serverId 'web-01'")
        .hasMessageContaining("'clone'");
  }

  @Test
  void staleConfigBlocksShutdownAndOfflineUpdates() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web);
    web.setName("renamed");
    web.setCpu(3);
    Harmonia h = new Harmonia("it", connect);
    h.plan(inventory(web), false);
    new DomainOps(connect).updateAutostart("web-01", true);
    DomainState before = state("web-01");
    h.reconcile(1);
    assertThat(h.failures()).isOne();
    assertThat(state("web-01")).isEqualTo(before);
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("changed - run --plan again");
  }

  @Test
  void nameTakenAfterPreflightLeavesBothDomainsUntouched() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web);
    web.setName("renamed");
    web.setRam(1536);
    web.setLaunch(false);
    Harmonia h = new Harmonia("it", connect);
    h.plan(inventory(web), false);
    assertThat(h.preflight().ok()).isTrue();
    connect
        .domainDefineXML(
            "<domain type='test'><name>renamed</name><memory>262144</memory><vcpu>1</vcpu><os><type>hvm</type></os></domain>")
        .free();
    DomainState source = state("web-01");
    DomainState occupant = state("renamed");

    h.reconcile(1);

    assertThat(h.failures()).isOne();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("already in use");
    assertThat(state("web-01")).isEqualTo(source);
    assertThat(state("renamed")).isEqualTo(occupant);
  }

  @Test
  void offlineUpdateAndRecoveryCannotFollowAReusedTargetName() throws Exception {
    createAndInitialize(server("web-01"));
    DomainState original = state("web-01");
    assertThat(original.active()).isTrue();
    String replacementUuid = java.util.UUID.randomUUID().toString();
    DomainOps domains = new DomainOps(connect);
    assertThatThrownBy(
            () ->
                domains.renameDomain(
                    original,
                    "renamed",
                    true,
                    pinned -> {
                      Domain renamed = connect.domainLookupByUUIDString(original.uuid());
                      try {
                        String xml =
                            renamed
                                .getXMLDesc(Domain.XMLFlags.INACTIVE)
                                .replace(original.uuid(), replacementUuid);
                        renamed.undefine();
                        connect.domainDefineXML(xml).free();
                      } finally {
                        renamed.free();
                      }
                      pinned.updateCpu("renamed", 3);
                    }))
        .isInstanceOfSatisfying(
            LibvirtException.class,
            e -> {
              assertThat(e.getError().getCode())
                  .isEqualTo(org.libvirt.Error.ErrorNumber.VIR_ERR_NO_DOMAIN);
              assertThat(e.getSuppressed()).hasSize(1);
              assertThat(e.getSuppressed()[0])
                  .isInstanceOfSatisfying(
                      LibvirtException.class,
                      restart ->
                          assertThat(restart.getError().getCode())
                              .isEqualTo(org.libvirt.Error.ErrorNumber.VIR_ERR_NO_DOMAIN));
            });
    DomainState replacement = state("renamed");
    assertThat(replacement.uuid()).isEqualTo(replacementUuid);
    assertThat(replacement.cpu()).isEqualTo(original.cpu());
    assertThat(replacement.active()).isFalse();
  }

  @ParameterizedTest
  @CsvSource({"false,true", "true,false", "false,false"})
  void offlineUpdateFailureDoesNotStartAVmUnlessRestoringService(boolean running, boolean launch)
      throws Exception {
    createAndInitialize(server("web-01"));
    DomainOps domains = new DomainOps(connect);
    if (!running) domains.shutdownDomain("web-01");
    DomainState original = state("web-01");
    assertThatThrownBy(
            () ->
                domains.renameDomain(
                    original,
                    "renamed",
                    launch,
                    pinned -> {
                      throw new IllegalStateException("offline update failed");
                    }))
        .hasMessage("offline update failed");
    DomainState renamed = state("renamed");
    assertThat(renamed.uuid()).isEqualTo(original.uuid());
    assertThat(renamed.active()).isFalse();
  }

  @ParameterizedTest
  @CsvSource({"root,true", "data,false"})
  void renameAndDiskGrowthAreBlockedEvenIfTheGuestStartsOrTheDiskChanges(
      String disk, boolean startGuest) throws Exception {
    Server web = server("web-01");
    web.setExtraDisks(List.of(extraDisk("data", 5)));
    createAndInitialize(web);
    DomainOps domains = new DomainOps(connect);
    domains.shutdownDomain("web-01");
    web.setLaunch(false);
    web.setName("renamed");
    if (disk.equals("root")) web.setDisk(30);
    else web.setExtraDisks(List.of(extraDisk("data", 10)));
    Harmonia h = new Harmonia("it", connect);
    Plan plan = h.plan(inventory(web), false);
    assertThat(plan.getToUpdate().get(web.getId()).toGrow()).hasSize(1);
    Preflight preflight = h.preflight();
    assertThat(preflight.blockers(web.getId()).toString()).contains("separate runs");
    plan.print("it", false, preflight);
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("blocked", "separate runs");

    String plannedVolume = plan.getToUpdate().get(web.getId()).toGrow().get(0).path();
    long capacityBefore = capacityBytes(plannedVolume);
    String replacementVolume = IMAGES + "web-02.qcow2";
    long replacementCapacityBefore = capacityBytes(replacementVolume);
    if (startGuest) domains.startDomain("web-01");
    else replaceDataDiskReference(replacementVolume);

    DomainState before = state("web-01");
    if (!startGuest)
      assertThat(before.diskPaths()).contains(replacementVolume).doesNotContain(plannedVolume);
    out.reset();
    h.reconcile(1);
    assertThat(h.failures()).isOne();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("separate runs");
    assertThat(state("web-01")).isEqualTo(before);
    assertThat(domains.isDefined("renamed")).isFalse();
    assertThat(capacityBytes(plannedVolume)).isEqualTo(capacityBefore);
    assertThat(capacityBytes(replacementVolume)).isEqualTo(replacementCapacityBefore);
  }

  private void replaceDataDiskReference(String replacementVolume) throws Exception {
    Domain source = connect.domainLookupByName("web-01");
    try {
      String xml = source.getXMLDesc(Domain.XMLFlags.INACTIVE);
      String oldPath = IMAGES + "web-01-data.qcow2";
      assertThat(xml).contains("file='" + oldPath + "'");
      connect
          .domainDefineXML(
              xml.replace("file='" + oldPath + "'", "file='" + replacementVolume + "'"))
          .free();
    } finally {
      source.free();
    }
  }

  @Test
  void missingNativeRenameSupportIsReportedBeforeGuestShutdown() throws Exception {
    createAndInitialize(server("web-01"));
    DomainState before = state("web-01");
    try (var binding = org.mockito.Mockito.mockStatic(org.libvirt.DomainRename.class)) {
      binding
          .when(org.libvirt.DomainRename::prepare)
          .thenThrow(new IllegalStateException("missing native symbol"));
      assertThatThrownBy(
              () -> new DomainOps(connect).renameDomain(before, "renamed", false, pinned -> {}))
          .hasMessage("missing native symbol");
    }
    assertThat(state("web-01")).isEqualTo(before);
  }

  @Test
  void occupiedNameBlocksRename() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web, server("web-02"));
    web.setName("web-02");
    Harmonia h = new Harmonia("it", connect);
    Plan plan = h.plan(inventory(web), false);
    assertThat(plan.getToUpdate().get("web-01").diff()).contains("name web-01->web-02");
    assertThat(h.preflight().blockers("web-01").toString()).contains("already in use");
  }
}
