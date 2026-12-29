package com.mnemosyne.app.libvirt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mnemosyne.app.http.CloudInitServer;
import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.InitMarker;
import com.mnemosyne.app.model.Plan;
import com.mnemosyne.app.model.Preflight;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.utils.XmlUtil;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.libvirt.Connect;
import org.libvirt.LibvirtException;

@DisplayName("Harmonia reconciliation scenarios")
public class HarmoniaLibvirtReconcileIT extends HarmoniaLibvirtTestSupport {

  @Test
  void aVmDroppedFromTheInventory_isDeleted_withTheVolumesItCreatedButNotTheOnesItFound()
      throws Exception {
    // Arrange
    Server web = server("web-01");
    web.setExtraDisks(List.of(extraDisk("data", 5)));
    createAndInitialize(web, server("web-02"));
    // Act
    Harmonia h = apply(inventory(server("web-02")), 1);
    // Assert
    assertThat(h.failures()).isZero();
    assertThatThrownBy(() -> connect.domainLookupByName("web-01"))
        .isInstanceOf(LibvirtException.class);
    assertThat(volumeExists(IMAGES + "web-01-data.qcow2")).isFalse();
    assertThat(volumeExists(IMAGES + "web-01.qcow2")).isTrue();
    assertThat(state("web-02").active()).isTrue();
  }

  @Test
  void deleteDisable_leavesAVmDroppedFromTheInventoryAlone() throws Exception {
    // Arrange
    createAndInitialize(server("web-01"));
    // Act
    Harmonia h = new Harmonia("it", connect);
    Plan plan = h.plan(Map.of(), true);
    h.reconcile(1);
    // Assert
    assertThat(plan.getToDelete()).isEmpty();
    assertThat(state("web-01").active()).isTrue();
  }

  @Test
  void joiningAnEmptyGroupLeavesManagedDomainsAlone() throws Exception {
    createAndInitialize(server("web-01"));
    DomainState before = state("web-01");
    Harmonia h = new Harmonia("it", connect);
    h.plan(Map.of(), false);
    assertThat(h.joinPreflight().ok()).isTrue();

    h.join(1);

    assertThat(h.failures()).isZero();
    assertThat(state("web-01")).isEqualTo(before);
  }

  @Test
  void anUnmanagedDomain_isNeverTouched_andJoinAdoptsIt() throws Exception {
    // Arrange: a domain somebody defined by hand, under a name the inventory uses
    connect
        .domainDefineXML(
            "<domain type='test'><name>legacy</name><memory unit='MiB'>1024</memory>"
                + "<vcpu>2</vcpu><os><type arch='x86_64'>hvm</type></os></domain>")
        .free();
    Harmonia untouched = apply(Map.of(), 1);
    assertThat(untouched.failures()).isZero();
    assertThat(state("legacy").managed()).isFalse();
    // Act
    Harmonia h = new Harmonia("it", connect);
    Plan plan = h.plan(inventory(server("legacy")), false);
    h.join(1);
    // Assert
    assertThat(plan.getToCreate()).isEmpty();
    assertThat(plan.getToAdopt()).containsOnlyKeys("legacy");
    DomainState s = state("legacy");
    assertThat(s.managed()).isTrue();
    assertThat(s.serverId()).isEqualTo("legacy");
    assertThat(s.init().state()).isEqualTo(InitMarker.ADOPTED);
    assertThat(s.ownedPaths()).isEmpty();
  }

  @Test
  void aSandboxVm_isNeverAdoptedCreatedOrDeleted_andItsNameBlocksTheRun() throws Exception {
    String sb = "sb-0123456789abcdef0123456789abcdef";
    connect
        .domainDefineXML(
            "<domain type='test'><name>"
                + sb
                + "</name><memory unit='MiB'>1024</memory><vcpu>2</vcpu>"
                + "<os><type arch='x86_64'>hvm</type></os><metadata>"
                + "<mnem:mnemosyne xmlns:mnem='"
                + XmlUtil.MNEM_NS
                + "'><mnem:managedBy>mnemosyne-sandbox</mnem:managedBy></mnem:mnemosyne>"
                + "</metadata></domain>")
        .free();
    Harmonia h = new Harmonia("it", connect);
    Plan plan = h.plan(inventory(server(sb)), false, true);
    Preflight preflight = h.preflight();
    Preflight joinPreflight = h.joinPreflight();
    h.join(1);
    h.reconcile(1);
    String reason =
        "name '" + sb + "' is reserved for sandbox VMs (sb-<32 hex>) - choose another name";
    assertThat(preflight.blockers(sb)).containsExactly(reason);
    assertThat(joinPreflight.blockers(sb)).containsExactly(reason);
    assertThat(plan.getToAdopt()).isEmpty();
    assertThat(plan.getToCreate()).isEmpty();
    assertThat(plan.getToDelete()).isEmpty();
    DomainState s = state(sb);
    assertThat(s.sandbox()).isTrue();
    assertThat(s.serverId()).isNull();
    assertThat(volumeExists(IMAGES + sb + ".qcow2")).isFalse();
    assertThat(connect.listAllDomains(0)).hasSize(1);
  }

  @Test
  void preflight_findsWhatIsMissingOnTheHost_andNothingIsApplied() throws Exception {
    // Arrange
    Server noPool = server("web-01");
    noPool.setPool("fast-ssd");
    Server noImage = server("web-02");
    noImage.setVolLookup("rocky-9.qcow2");
    Server noNetwork = server("db-01");
    noNetwork.setNetwork("host-bridge");
    Harmonia h = new Harmonia("it", connect);
    h.plan(inventory(noPool, noImage, noNetwork), false);
    // Act
    Preflight preflight = h.preflight();
    // Assert
    assertThat(preflight.getProblems().keySet())
        .extracting(Preflight.Problem::resource)
        .contains("pool 'fast-ssd'", "image 'rocky-9.qcow2'", "network 'host-bridge'");
    assertThat(preflight.blockers("web-01")).isNotEmpty();
    assertThat(preflight.blockers("web-02")).isNotEmpty();
    assertThat(preflight.blockers("db-01")).isNotEmpty();
    assertThat(connect.listAllDomains(0)).isEmpty();
  }

  @Test
  void aCloneThatCannotBeBroughtToSize_isTakenBack_andTheVmIsSkipped() throws Exception {
    // Arrange: no db-01.qcow2 in the pool, so the root disk is cloned from the base image, and the
    // test driver refuses the resize that follows.
    Server db = server("db-01");
    // Act
    Harmonia h = apply(inventory(db), 1);
    // Assert
    assertThat(h.failures()).isEqualTo(1);
    assertThat(volumeExists(IMAGES + "db-01.qcow2")).isFalse();
    assertThat(volumeExists(IMAGES + BASE_IMAGE)).isTrue();
    assertThat(connect.listAllDomains(0)).isEmpty();
    assertThat(CloudInitServer.unfinished()).doesNotContain("db-01");
  }

  @Test
  void twoGroupsOnOneHypervisor_areRefused_whateverAddressReachedIt() throws Exception {
    // Arrange: a second connection to the same node, as a group naming the host by another address.
    Path node = Path.of(HarmoniaLibvirtIT.class.getResource("/libvirt/test-node.xml").toURI());
    Connect second = new Connect("test://" + node.toAbsolutePath());
    try {
      List<Harmonia> groups =
          List.of(new Harmonia("by-ip", connect), new Harmonia("by-name", second));
      assertThatThrownBy(() -> Harmonia.refuseSharedHypervisors(groups))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("'by-ip' and 'by-name' reach the same hypervisor");
    } finally {
      second.close();
    }
  }
}
