package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Domain;
import org.libvirt.DomainInfo;
import org.libvirt.DomainSnapshot;

class SnapshotsTest {
  private final Lease lease =
      new Lease(
          "sb-" + "1a".repeat(16),
          "lab",
          "build",
          "images",
          "lab-net",
          "debian",
          "192.0.2.11/24",
          1,
          1024,
          10,
          100,
          200,
          "client");
  private final Domain domain = mock(Domain.class);
  private final DomainSnapshot snap = mock(DomainSnapshot.class);
  private final String vm =
      """
    <domain>
      <name>%s</name><uuid>%s</uuid>%s
      <devices>
        <interface><source network='lab-net'/></interface>
        <disk type='file' device='disk'>
          <driver type='qcow2'/><source file='/pool/%s'/><target dev='vda'/>
        </disk>
        <disk type='file' device='disk'>
          <driver type='raw'/><source file='/pool/%s'/><target dev='vdb'/><readonly/>
        </disk>
      </devices>
    </domain>
    """
          .formatted(lease.id(), lease.uuid(), lease.metadata(), lease.root(), lease.seed());
  private final String xml =
      """
    <domainsnapshot>
      <name>mnem-clean</name><description>mnemosyne-sandbox:%s</description>
      <state>running</state><memory snapshot='internal'/>
      <disks>
        <disk name='vda' snapshot='internal'/>
        <disk name='vdb' snapshot='no'/>
      </disks>
      %s
    </domainsnapshot>
    """
          .formatted(lease.id(), vm);

  @BeforeEach
  void setup() throws Exception {
    when(domain.getUUIDString()).thenReturn(lease.uuid());
    when(domain.getXMLDesc(anyInt())).thenReturn(vm);
    when(domain.isPersistent()).thenReturn(1);
    when(domain.isActive()).thenReturn(1);
    var info = new DomainInfo();
    info.state = DomainInfo.DomainState.VIR_DOMAIN_RUNNING;
    when(domain.getInfo()).thenReturn(info);
    when(domain.snapshotListNames()).thenReturn(new String[] {"mnem-clean"});
    when(domain.snapshotNum()).thenReturn(1);
    when(domain.snapshotLookupByName("mnem-clean")).thenReturn(snap);
    when(snap.getXMLDesc(0)).thenReturn(xml);
  }

  @Test
  void createsInternalSnapshotExcludingSeed() throws Exception {
    var created = mock(DomainSnapshot.class);
    when(domain.snapshotCreateXML(anyString())).thenReturn(created);
    Snapshots.create(domain, lease, "second");
    verify(domain)
        .snapshotCreateXML(
            assertArg(
                s ->
                    assertThat(s)
                        .contains(
                            "<name>mnem-second</name>",
                            "<description>mnemosyne-sandbox:" + lease.id() + "</description>",
                            "<memory snapshot='internal'/>",
                            "<disk name='vda' snapshot='internal'/>",
                            "<disk name='vdb' snapshot='no'/>")));
    verify(created).free();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "../foo", "a/b", "a b", "<name>", "-foo", "clean"})
  void noUnsafeNamesOrReplacement(String name) throws Exception {
    assertThatThrownBy(() -> Snapshots.create(domain, lease, name))
        .isInstanceOf(IllegalArgumentException.class);
    verify(domain, never()).snapshotCreateXML(anyString());
  }

  @Test
  void restoresAndClearsOnlyVerifiedSnapshots() throws Exception {
    assertThat(Snapshots.list(domain, lease)).containsExactly("clean");
    Snapshots.restore(domain, lease, "clean");
    verify(domain).revertToSnapshot(snap);
    when(domain.snapshotNum()).thenReturn(1, 0);
    Snapshots.clear(domain, lease);
    verify(snap).delete(0);
    verify(snap, times(5)).free();
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
    mnemosyne-sandbox: | other:
    mnem-clean | mnem-stale
    internal | external
    snapshot='no' | snapshot='internal'
    <disk name='vda' snapshot='internal'/> | <disk name='vda' snapshot='internal'><source/></disk>
    <disk name='vdb' snapshot='no'/> | <disk name='vdc' snapshot='no'/>
    /pool/ | /other/
    qcow2 | raw
    <readonly/> | <writable/>
    owner="lab" | owner="other"
    session="build" | session="other"
    name="client" | name="server"
    expires="200" | expires="500"
    lab-net | other-net
    """)
  void changedSnapshotBlocksRevertAndDelete(String from, String to) throws Exception {
    when(snap.getXMLDesc(0)).thenReturn(xml.replace(from, to));
    assertThatThrownBy(() -> Snapshots.restore(domain, lease, "clean"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> Snapshots.clear(domain, lease))
        .isInstanceOf(IllegalStateException.class);
    verify(domain, never()).revertToSnapshot(any());
    verify(snap, never()).delete(anyInt());
  }

  @Test
  void olderSnapshotRestoresTheExtendedLeaseAndCanBeRemoved() throws Exception {
    var next = lease.extend(Duration.ofSeconds(30), Duration.ofMinutes(5));
    var extended = vm.replace(lease.metadata(), next.metadata());
    when(domain.getXMLDesc(anyInt())).thenReturn(extended);
    assertThat(Snapshots.list(domain, next)).containsExactly("clean");
    doAnswer(
            i -> {
              when(domain.getXMLDesc(anyInt())).thenReturn(vm);
              return null;
            })
        .when(domain)
        .revertToSnapshot(snap);
    doAnswer(
            i -> {
              when(domain.getXMLDesc(anyInt())).thenReturn(extended);
              return null;
            })
        .when(domain)
        .setMetadata(anyInt(), anyString(), anyString(), anyString(), anyInt());
    Snapshots.restore(domain, next, "clean");
    var order = inOrder(domain);
    order.verify(domain).revertToSnapshot(snap);
    order
        .verify(domain)
        .setMetadata(
            Domain.MetadataType.ELEMENT,
            next.metadataElement(),
            "m",
            Lease.NS,
            Domain.ModificationImpact.CONFIG | Domain.ModificationImpact.LIVE);
    when(domain.snapshotNum()).thenReturn(1, 0);
    Snapshots.clear(domain, next);
    verify(snap).delete(0);
  }

  @Test
  void mismatchedSavedExpiriesBlockRevert() throws Exception {
    String inactive =
        vm.replace("domain>", "inactiveDomain>").replace("expires=\"200\"", "expires=\"190\"");
    when(snap.getXMLDesc(0))
        .thenReturn(xml.replace("</domainsnapshot>", inactive + "</domainsnapshot>"));
    assertThatThrownBy(() -> Snapshots.restore(domain, lease, "clean"))
        .isInstanceOf(IllegalStateException.class);
    verify(domain, never()).revertToSnapshot(any());
  }

  @Test
  void rejectsAnotherPersistentDefinitionInSnapshot() throws Exception {
    String inactive = vm.replace("domain>", "inactiveDomain>").replace("/pool/", "/other/");
    when(snap.getXMLDesc(0))
        .thenReturn(xml.replace("</domainsnapshot>", inactive + "</domainsnapshot>"));
    assertThatThrownBy(() -> Snapshots.restore(domain, lease, "clean"))
        .isInstanceOf(IllegalStateException.class);
    verify(domain, never()).revertToSnapshot(any());
  }

  @Test
  void rechecksBeforeReverting() throws Exception {
    when(snap.getXMLDesc(0)).thenReturn(xml, xml.replace("/pool/", "/other/"));
    assertThatThrownBy(() -> Snapshots.restore(domain, lease, "clean"))
        .isInstanceOf(IllegalStateException.class);
    verify(domain, never()).revertToSnapshot(any());
    verify(snap, times(2)).free();
  }

  @Test
  void validatesAllSnapshotsBeforeDeletingOne() throws Exception {
    when(domain.snapshotListNames()).thenReturn(new String[] {"mnem-clean", "foreign"});
    when(domain.snapshotNum()).thenReturn(2);
    assertThatThrownBy(() -> Snapshots.clear(domain, lease))
        .isInstanceOf(IllegalStateException.class);
    verify(snap, never()).delete(anyInt());
    verify(domain, never()).snapshotLookupByName("foreign");
  }

  @Test
  void liveAndPersistentDisksMustMatch() throws Exception {
    when(domain.getXMLDesc(0)).thenReturn(vm.replace("/pool/", "/other/"));
    assertThatThrownBy(() -> Snapshots.create(domain, lease, "second"))
        .isInstanceOf(IllegalStateException.class);
    verify(domain, never()).snapshotCreateXML(anyString());
  }

  @Test
  void refusesPausedGuest() throws Exception {
    domain.getInfo().state = DomainInfo.DomainState.VIR_DOMAIN_PAUSED;
    assertThatThrownBy(() -> Snapshots.create(domain, lease, "paused"))
        .isInstanceOf(IllegalStateException.class);
    verify(domain, never()).snapshotCreateXML(anyString());
  }

  @Test
  void liveBackingChainMayBeOmittedButNeverReplaced() throws Exception {
    String backing =
        "<backingStore type='file'><source file='/pool/base.qcow2'/><backingStore/></backingStore>";
    String live = vm.replace("<target dev='vda'/>", "<target dev='vda'/>" + backing);
    when(domain.getXMLDesc(0)).thenReturn(live);
    assertThat(Snapshots.list(domain, lease)).containsExactly("clean");
    when(snap.getXMLDesc(0)).thenReturn(xml.replace(vm, live.replace("base.qcow2", "other.qcow2")));
    assertThatThrownBy(() -> Snapshots.restore(domain, lease, "clean"))
        .isInstanceOf(IllegalStateException.class);
    verify(domain, never()).revertToSnapshot(any());
  }

  @Test
  void stoppedDomainUsesBackingPathFromPool() throws Exception {
    var conn = mock(org.libvirt.Connect.class);
    var volume = mock(org.libvirt.StorageVol.class);
    when(domain.isActive()).thenReturn(0);
    when(domain.getConnect()).thenReturn(conn);
    when(conn.storageVolLookupByPath("/pool/" + lease.root())).thenReturn(volume);
    when(volume.getXMLDesc(0))
        .thenReturn("<volume><backingStore><path>/pool/base.qcow2</path></backingStore></volume>");
    String saved =
        xml.replace(
            "<target dev='vda'/>",
            "<target dev='vda'/><backingStore type='file'><source file='/pool/base.qcow2'/></backingStore>");
    when(snap.getXMLDesc(0)).thenReturn(saved, saved.replace("base.qcow2", "foreign.qcow2"));
    assertThat(Snapshots.list(domain, lease)).containsExactly("clean");
    assertThatThrownBy(() -> Snapshots.clear(domain, lease))
        .isInstanceOf(IllegalStateException.class);
    verify(snap, never()).delete(anyInt());
  }
}
