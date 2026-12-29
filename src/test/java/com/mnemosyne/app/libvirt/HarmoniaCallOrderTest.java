package com.mnemosyne.app.libvirt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.model.Plan;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.utils.XmlUtil;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Domain;
import org.libvirt.StorageVol;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class HarmoniaCallOrderTest extends HarmoniaTestHost {
  private static final String WEB = "web-01";
  private static final String DATA = "web-01-data";

  @ParameterizedTest
  @ValueSource(ints = {1, 2})
  void allDeletesFinishBeforeAnyUpdateAndAllUpdatesBeforeAnyCreate(int parallel) throws Exception {
    List<String> old = List.of("old-01", "old-02");
    List<String> updates = List.of("web-01", "web-02");
    List<String> creates = List.of("db-01", "db-02");
    Domain[] removed = new Domain[2];
    StorageVol[] disks = new StorageVol[2];
    Domain[] started = new Domain[2];
    for (int i = 0; i < 2; i++) {
      removed[i] = existing(old.get(i), managedXml(old.get(i)), true);
      disks[i] = volume(old.get(i));
      started[i] = existing(updates.get(i), managedXml(updates.get(i)), false);
      volume(updates.get(i));
      newGuest(creates.get(i));
    }
    plan(server("db-02"), server("web-02"), server("db-01"), server("web-01"));

    harmonia.reconcile(parallel);

    for (int i = 0; i < 2; i++) {
      for (String update : updates) {
        InOrder order = inOrder(connect, removed[i], disks[i]);
        order.verify(removed[i]).destroy();
        order.verify(removed[i]).undefine();
        order.verify(connect).storageVolLookupByPath(path(old.get(i)));
        order.verify(disks[i]).delete(0);
        order.verify(connect).domainLookupByName(update);
      }
      InOrder order = inOrder(started[i], connect);
      order.verify(started[i]).create();
      order.verify(connect, times(2)).storagePoolLookupByName("default");
    }
    assertThat(harmonia.failures()).isZero();
    assertThat(report())
        .contains("[ test ]  delete: 2, update: 2, create: 2")
        .containsSubsequence(
            "- old-01",
            path("old-01"),
            "- old-02",
            path("old-02"),
            "~ web-01",
            "~ web-02",
            "+ db-01",
            "+ db-02");
  }

  private Server fullUpdate() {
    Server web = server(WEB, extra("data"));
    web.setDisk(20);
    web.setCpu(4);
    web.setRam(2048);
    web.setAutostart(true);
    return web;
  }

  @Test
  void offlineUpdateRecordsOwnershipThenAttachesGrowsAndAppliesSettingsBeforeBoot()
      throws Exception {
    Domain d = existing(WEB, managedXml(WEB), false);
    StorageVol root = volume(WEB);
    StorageVol data = blank(DATA);
    when(connect.domainDefineXML(anyString())).thenReturn(d);
    plan(fullUpdate());

    harmonia.reconcile(1);

    InOrder order = inOrder(connect, pool, d, root, data);
    order.verify(d).getXMLDesc(0);
    order.verify(pool).storageVolCreateXML(contains(DATA + ".qcow2"), eq(0));
    order.verify(data).getPath();
    ArgumentCaptor<String> metadata = ArgumentCaptor.forClass(String.class);
    order
        .verify(d)
        .setMetadata(
            eq(Domain.MetadataType.ELEMENT),
            metadata.capture(),
            eq("mnem"),
            eq(XmlUtil.MNEM_NS),
            eq(Domain.ModificationImpact.CONFIG));
    assertThat(metadata.getValue())
        .containsSubsequence(
            "<disk path='" + path(WEB) + "'/>",
            "<disk path='" + path(DATA) + "'/>",
            "<init state='finished'/>");
    order.verify(d).attachDeviceFlags(contains(path(DATA)), eq(Domain.DeviceModifyFlags.CONFIG));
    order.verify(connect).storageVolLookupByPath(path(WEB));
    order.verify(root).resize(20 * GIB, 0);
    order.verify(d).setVcpusFlags(4, Domain.VcpuFlags.CONFIG | Domain.VcpuFlags.MAXIMUM);
    order.verify(d).setVcpusFlags(4, Domain.VcpuFlags.CONFIG);
    order.verify(d).getXMLDesc(Domain.XMLFlags.INACTIVE);
    order.verify(connect).domainDefineXML(contains("<memory unit=\"KiB\">2097152</memory>"));
    order.verify(d).setAutostart(true);
    order.verify(d).create();
    verify(d, never()).attachDeviceFlags(anyString(), eq(Domain.DeviceModifyFlags.LIVE));
    assertThat(harmonia.failures()).isZero();
    assertThat(report())
        .containsSubsequence(
            "~ web-01",
            "vdb data in pool 'default'",
            "root disk grown 10G->20G (the guest sees it at its next boot)",
            "the guest's partition and filesystem are untouched - extend them yourself")
        .doesNotContain("applies after");
  }

  @Test
  void liveUpdateCarriesDetachedRecordsForwardAcrossAttachmentsAndShutsDownLast() throws Exception {
    Domain d = runningDomainWithDetachedDisk();
    volume(WEB);
    blank(DATA);
    reused("web-01-logs");
    Server web = server(WEB, extra("data"), extra("logs"));
    web.setDisk(20);
    web.setCpu(4);
    web.setAutostart(true);
    web.setLaunch(false);
    plan(web);

    harmonia.reconcile(1);

    InOrder order = inOrder(d);
    ArgumentCaptor<String> records = ArgumentCaptor.forClass(String.class);
    for (String target : List.of("vdb", "vdc")) {
      order
          .verify(d)
          .setMetadata(
              eq(Domain.MetadataType.ELEMENT),
              records.capture(),
              eq("mnem"),
              eq(XmlUtil.MNEM_NS),
              eq(Domain.ModificationImpact.CONFIG | Domain.ModificationImpact.LIVE));
      ArgumentCaptor<String> disk = ArgumentCaptor.forClass(String.class);
      order.verify(d).attachDeviceFlags(disk.capture(), eq(Domain.DeviceModifyFlags.CONFIG));
      assertThat(disk.getValue()).contains("dev=\"" + target + "\"");
      order.verify(d).attachDeviceFlags(disk.getValue(), Domain.DeviceModifyFlags.LIVE);
    }
    String owned =
        "<disks><disk path='/images/web-01.qcow2'/><disk path='/images/detached.qcow2'/>"
            + "<disk path='/images/web-01-data.qcow2'/></disks>";
    assertThat(records.getAllValues().get(0)).contains(owned, "<reused-disks></reused-disks>");
    assertThat(records.getValue())
        .contains(owned, "<reused-disks><volume path='/images/web-01-logs.qcow2'/></reused-disks>");
    order.verify(d).blockResize("vda", 20 * GIB, 1);
    order.verify(d).setVcpusFlags(4, Domain.VcpuFlags.CONFIG);
    order.verify(d).setAutostart(true);
    order.verify(d).shutdown();
    verify(d, never()).destroy();
    assertThat(harmonia.failures()).isZero();
    assertThat(report())
        .containsSubsequence("vdb data", "vdc logs", "root disk grown 10G->20G")
        .doesNotContain("applies after");
  }

  private Domain runningDomainWithDetachedDisk() throws Exception {
    String xml =
        managedXml(WEB)
            .replace("</mnem:disks>", "<mnem:disk path='/images/detached.qcow2'/></mnem:disks>");
    Domain d = existing(WEB, xml, true);
    AtomicBoolean running = new AtomicBoolean(true);
    when(d.isActive()).thenAnswer(call -> running.get() ? 1 : 0);
    doAnswer(
            call -> {
              running.set(false);
              return null;
            })
        .when(d)
        .shutdown();
    return d;
  }

  @Test
  void failedPersistentAttachLeavesRecordedVolumeAndStopsTheUpdate() throws Exception {
    Domain d = existing(WEB, managedXml(WEB), false);
    StorageVol root = volume(WEB);
    StorageVol data = blank(DATA);
    doThrow(failure("attach refused"))
        .when(d)
        .attachDeviceFlags(anyString(), eq(Domain.DeviceModifyFlags.CONFIG));
    plan(fullUpdate());

    harmonia.reconcile(1);

    InOrder order = inOrder(pool, d);
    order.verify(pool).storageVolCreateXML(contains(DATA + ".qcow2"), eq(0));
    order
        .verify(d)
        .setMetadata(
            anyInt(),
            contains("<disk path='" + path(DATA) + "'/>"),
            anyString(),
            anyString(),
            anyInt());
    order.verify(d).attachDeviceFlags(contains(path(DATA)), eq(Domain.DeviceModifyFlags.CONFIG));
    verify(d).setMetadata(anyInt(), anyString(), anyString(), anyString(), anyInt());
    verify(data, never()).delete(anyInt());
    verify(connect, never()).storageVolLookupByPath(path(DATA));
    verify(root, never()).resize(anyLong(), anyInt());
    verify(d, never()).setVcpusFlags(anyInt(), anyInt());
    verify(connect, never()).domainDefineXML(anyString());
    verify(d, never()).setAutostart(anyBoolean());
    verify(d, never()).create();
    assertThat(harmonia.failures()).isOne();
    assertThat(report())
        .contains("skipped: 1", "· web-01  (update failed: attach refused)")
        .doesNotContain("~ web-01");
  }

  @Test
  void retryOfRecordedReusedVolumeSkipsMetadataAndReportsFailedLivePlug() throws Exception {
    String xml =
        managedXml(WEB)
            .replace(
                "</mnem:disks>",
                "</mnem:disks><mnem:reused-disks><mnem:volume path='"
                    + path(DATA)
                    + "'/></mnem:reused-disks>");
    Domain d = existing(WEB, xml, true);
    when(d.getXMLDesc(0))
        .thenReturn(xml.replace("</devices>", "<disk><target dev='vdb'/></disk></devices>"));
    volume(WEB);
    reused(DATA);
    doThrow(failure("hot plug refused"))
        .when(d)
        .attachDeviceFlags(anyString(), eq(Domain.DeviceModifyFlags.LIVE));
    Server web = server(WEB, extra("data"));
    web.setCpu(4);
    plan(web);

    harmonia.reconcile(1);

    verify(d, never()).setMetadata(anyInt(), anyString(), anyString(), anyString(), anyInt());
    InOrder order = inOrder(pool, d);
    order.verify(pool).storageVolLookupByName(DATA + ".qcow2");
    ArgumentCaptor<String> disk = ArgumentCaptor.forClass(String.class);
    order.verify(d).attachDeviceFlags(disk.capture(), eq(Domain.DeviceModifyFlags.CONFIG));
    assertThat(disk.getValue()).contains("dev=\"vdc\"", path(DATA));
    order.verify(d).attachDeviceFlags(disk.getValue(), Domain.DeviceModifyFlags.LIVE);
    order.verify(d).setVcpusFlags(4, Domain.VcpuFlags.CONFIG);
    assertThat(harmonia.failures()).isZero();
    assertThat(report())
        .containsSubsequence(
            "applies after restart",
            "vdc data in pool 'default'",
            "reused existing volume",
            "(applies after power cycle)");
  }

  @Test
  void exhaustedLiveTargetsSkipProvisioningButAllowOtherSettings() throws Exception {
    Domain d = existing(WEB, managedXml(WEB), true);
    volume(WEB);
    StringBuilder live = new StringBuilder("<domain><devices>");
    for (char c = 'b'; c <= 'z'; c++)
      live.append("<disk><target dev='vd").append(c).append("'/></disk>");
    when(d.getXMLDesc(0)).thenReturn(live + "</devices></domain>");
    Server web = server(WEB, extra("data"));
    web.setAutostart(true);
    plan(web);

    harmonia.reconcile(1);

    InOrder order = inOrder(d);
    order.verify(d).getXMLDesc(0);
    order.verify(d).setAutostart(true);
    verify(connect, never()).storagePoolLookupByName(anyString());
    verify(d, never()).setMetadata(anyInt(), anyString(), anyString(), anyString(), anyInt());
    verify(d, never()).attachDeviceFlags(anyString(), anyInt());
    assertThat(report()).contains("data: no free target device name on this domain - not attached");
  }

  @Test
  void missingLiveTargetDoesNotResizeBehindQemuAndTheNextDiskStillGrows() throws Exception {
    Domain d = existing(WEB, managedXml(WEB, "data").replace("<target dev='vda'/>", ""), true);
    StorageVol root = volume(WEB);
    volume(DATA);
    Server web = server(WEB, extra("data"));
    web.setDisk(20);
    web.getExtraDisks().get(0).setSize(30);
    plan(web);

    harmonia.reconcile(1);

    verify(d).blockResize("vdb", 30 * GIB, 1);
    verify(d).blockResize(any(), anyLong(), anyInt());
    verify(root, never()).resize(anyLong(), anyInt());
    assertThat(report())
        .containsSubsequence(
            "root disk: no way to address this disk - not resized", "disk 'data' grown 10G->30G");
  }

  @Test
  void offlineGrowthWithoutAPathNeverGuessesAVolume() throws Exception {
    Domain d = existing(WEB, managedXml(WEB), false);
    volume(WEB);
    Server web = server(WEB);
    web.setDisk(20);
    web.setLaunch(false);
    Plan plan = plan(web);
    // The snapshot reader cannot measure a pathless disk, so only a supplied growth request reaches
    // this guard.
    Plan.Update u = plan.getToUpdate().get(WEB);
    Plan.DiskGrow growth = new Plan.DiskGrow("root disk", "vda", null, 10, 20);
    plan.getToUpdate()
        .put(
            WEB,
            new Plan.Update(web, u.actual(), List.of(), List.of(growth), List.of(), List.of()));
    clearInvocations(connect, d);

    harmonia.reconcile(1);

    verifyNoInteractions(connect, d);
    assertThat(report()).contains("root disk: no way to address this disk - not resized");
  }

  @Test
  void renameWithGrowthRefusesEveryHostCallEvenWhenPreflightIsBypassed() throws Exception {
    Domain d = existing(WEB, managedXml(WEB), true);
    StorageVol root = volume(WEB);
    Server web = fullUpdate();
    web.setName("web-02");
    plan(web);
    clearInvocations(connect, d, root);

    harmonia.reconcile(1);

    verifyNoInteractions(connect, d, root, pool);
    assertThat(harmonia.failures()).isOne();
    assertThat(report())
        .contains(
            "· web-01  (update failed: Apply the VM rename and disk growth in separate runs; keep existing disk sizes for the rename)");
  }
}
