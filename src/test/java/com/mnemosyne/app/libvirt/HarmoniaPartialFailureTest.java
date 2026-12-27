package com.mnemosyne.app.libvirt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.libvirt.Error.ErrorNumber.VIR_ERR_NO_DOMAIN;
import static org.libvirt.Error.ErrorNumber.VIR_ERR_NO_STORAGE_VOL;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.http.CloudInitServer;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.utils.XmlUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;
import org.libvirt.StorageVol;
import org.mockito.InOrder;

class HarmoniaPartialFailureTest extends HarmoniaTestHost {
  private static final String WEB = "web-01";
  private static final String DATA = "web-01-data";
  private static final String KEPT =
      " - created by this attempt, left in the pool: delete it by hand";
  private static final String DELETED = " - created by this attempt, deleted";

  @ParameterizedTest
  @ValueSource(strings = {"destroy", "undefine"})
  void domainFailureStopsDeletionBeforeAnyVolumeLookupButAllowsTheNextVm(String step)
      throws Exception {
    Domain d = existing(WEB, managedXml(WEB), true);
    StorageVol root = volume(WEB);
    Domain next = existing("web-02", managedXml("web-02"), false);
    StorageVol other = volume("web-02");
    LibvirtException refused = failure("  " + step + " refused  ");
    if (step.equals("destroy")) doThrow(refused).when(d).destroy();
    else doThrow(refused).when(d).undefine();
    plan();
    clearInvocations(connect);

    harmonia.reconcile(1);

    InOrder order = inOrder(d, next, other);
    order.verify(d).destroy();
    if (step.equals("destroy")) verify(d, never()).undefine();
    else order.verify(d).undefine();
    verify(connect, never()).storageVolLookupByPath(path(WEB));
    verify(root, never()).delete(anyInt());
    verify(next, never()).destroy();
    order.verify(next).undefine();
    order.verify(other).delete(0);
    assertThat(harmonia.failures()).isOne();
    assertThat(report())
        .containsSubsequence(
            "delete: 1, skipped: 1",
            "· web-01  (delete failed: " + step + " refused)",
            "- web-02",
            path("web-02"))
        .doesNotContain(path(WEB));
  }

  @Test
  void volumeFailureStillAttemptsRemainingVolumesAndCountsOneSkippedVm() throws Exception {
    Domain d = existing(WEB, managedXml(WEB, "data", "logs"), true);
    StorageVol root = volume(WEB);
    StorageVol data = volume(DATA);
    StorageVol logs = volume("web-01-logs");
    doThrow(failure("busy")).when(root).delete(0);
    doThrow(failure("read only")).when(data).delete(0);
    plan();

    harmonia.reconcile(1);

    InOrder order = inOrder(d, connect, root, data, logs);
    order.verify(d).destroy();
    order.verify(d).undefine();
    order.verify(connect).storageVolLookupByPath(path(WEB));
    order.verify(root).delete(0);
    order.verify(root).free();
    order.verify(connect).storageVolLookupByPath(path(DATA));
    order.verify(data).delete(0);
    order.verify(data).free();
    order.verify(connect).storageVolLookupByPath(path("web-01-logs"));
    order.verify(logs).delete(0);
    assertThat(harmonia.failures()).isOne();
    assertThat(report())
        .contains(
            "[ test ]  skipped: 1",
            "· web-01  (delete failed: Failed to delete 2 of 3 volumes for domain 'web-01')")
        .doesNotContain("- web-01", IMAGES);
  }

  private StorageVol cloneRoot() throws LibvirtException {
    StorageVol root = volume(WEB);
    StorageVol base = reused("base");
    LibvirtException absent = missing(VIR_ERR_NO_STORAGE_VOL);
    when(pool.storageVolLookupByName(WEB + ".qcow2")).thenThrow(absent);
    when(pool.storageVolCreateXMLFrom(anyString(), eq(base), eq(0))).thenReturn(root);
    return root;
  }

  private void rejectDefinition() throws LibvirtException {
    LibvirtException refused = failure("definition refused");
    when(connect.domainDefineXML(anyString()))
        .thenAnswer(
            call -> {
              assertThat(CloudInitServer.unfinished()).containsExactly(WEB);
              throw refused;
            });
  }

  @Test
  void failedDefinitionUnregistersSeedAndDeletesOnlyTheNewRootAndNewExtra() throws Exception {
    StorageVol root = cloneRoot();
    StorageVol reused = reused("web-01-logs");
    StorageVol data = blank(DATA);
    rejectDefinition();
    LibvirtException absent = missing(VIR_ERR_NO_DOMAIN);
    when(connect.domainLookupByName(WEB))
        .thenAnswer(
            call -> {
              assertThat(CloudInitServer.unfinished()).isEmpty();
              throw absent;
            });
    Server web = server(WEB, extra("logs"), extra("data"));
    web.setLaunch(false);
    plan(web);

    harmonia.reconcile(1);

    InOrder order = inOrder(connect, pool, root, data);
    order.verify(pool).storageVolCreateXMLFrom(contains("web-01.qcow2"), any(), eq(0));
    order.verify(root).resize(10 * GIB, 0);
    order.verify(pool).storageVolLookupByName("web-01-logs.qcow2");
    order.verify(pool).storageVolCreateXML(contains("web-01-data.qcow2"), eq(0));
    order.verify(connect).domainDefineXML(contains(web.getInit().token()));
    order.verify(connect).domainLookupByName(WEB);
    order.verify(connect).storageVolLookupByPath(path(WEB));
    order.verify(root).delete(0);
    order.verify(connect).storageVolLookupByPath(path(DATA));
    order.verify(data).delete(0);
    verify(connect, never()).storageVolLookupByPath(path("web-01-logs"));
    verify(reused, never()).delete(anyInt());
    assertThat(CloudInitServer.unfinished()).isEmpty();
    assertThat(harmonia.hasPendingStop()).isFalse();
    assertThat(harmonia.failures()).isOne();
    assertThat(report())
        .containsSubsequence(
            "skipped: 1",
            "· web-01  (create failed: definition refused)",
            path(WEB) + DELETED,
            path(DATA) + DELETED)
        .doesNotContain(path("web-01-logs"));
  }

  @Test
  void secondExtraFailsBeforeDefinitionAndOnlyTheFirstExtraNeedsCleanup() throws Exception {
    StorageVol root = reused(WEB);
    StorageVol first = blank(DATA);
    LibvirtException absent = missing(VIR_ERR_NO_STORAGE_VOL);
    when(pool.storageVolLookupByName("web-01-logs.qcow2")).thenThrow(absent);
    LibvirtException full = failure("pool full");
    when(pool.storageVolCreateXML(contains("web-01-logs.qcow2"), eq(0))).thenThrow(full);
    LibvirtException undefined = missing(VIR_ERR_NO_DOMAIN);
    when(connect.domainLookupByName(WEB)).thenThrow(undefined);
    plan(server(WEB, extra("data"), extra("logs")));

    harmonia.reconcile(1);

    InOrder order = inOrder(pool, first, connect);
    order.verify(pool).storageVolCreateXML(contains("web-01-data.qcow2"), eq(0));
    order.verify(first).getPath();
    order.verify(pool).storageVolCreateXML(contains("web-01-logs.qcow2"), eq(0));
    order.verify(connect).domainLookupByName(WEB);
    order.verify(connect).storageVolLookupByPath(path(DATA));
    order.verify(first).delete(0);
    verify(connect).storageVolLookupByPath(anyString());
    verify(root, never()).delete(anyInt());
    verify(connect, never()).domainDefineXML(anyString());
    assertThat(CloudInitServer.unfinished()).isEmpty();
    assertThat(harmonia.failures()).isOne();
    assertThat(report())
        .containsSubsequence("create failed: pool full", path(DATA) + DELETED)
        .doesNotContain(path(WEB), path("web-01-logs"));
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void failedBootKeepsBothVolumesIfTheDomainRemainsOrItsLookupFails(boolean lookupFails)
      throws Exception {
    StorageVol root = cloneRoot();
    StorageVol data = blank(DATA);
    Domain d = mock(Domain.class);
    when(connect.domainDefineXML(anyString())).thenReturn(d);
    doThrow(failure("boot refused")).when(d).create();
    doThrow(failure("still defined")).when(d).undefine();
    if (lookupFails) {
      LibvirtException unavailable = failure("lookup failed");
      when(connect.domainLookupByName(WEB)).thenReturn(d).thenThrow(unavailable);
    } else when(connect.domainLookupByName(WEB)).thenReturn(d);
    Server web = server(WEB, extra("data"));
    web.setAutostart(true);
    web.setLaunch(false);
    plan(web);

    harmonia.reconcile(1);

    InOrder order = inOrder(connect, d);
    order.verify(connect).domainDefineXML(anyString());
    order.verify(d).setAutostart(true);
    order.verify(d).create();
    order.verify(connect).domainLookupByName(WEB);
    order.verify(d).undefine();
    order.verify(connect).domainLookupByName(WEB);
    verify(connect, never()).storageVolLookupByPath(anyString());
    verify(root, never()).delete(anyInt());
    verify(data, never()).delete(anyInt());
    assertThat(CloudInitServer.unfinished()).isEmpty();
    assertThat(harmonia.hasPendingStop()).isFalse();
    assertThat(harmonia.failures()).isOne();
    assertThat(report())
        .containsSubsequence("create failed: boot refused", path(WEB) + KEPT, path(DATA) + KEPT);
  }

  @Test
  void partialRollbackReportsOnlyTheBusyVolumeForManualCleanup() throws Exception {
    reused(WEB);
    StorageVol data = blank(DATA);
    StorageVol logs = blank("web-01-logs");
    rejectDefinition();
    LibvirtException absent = missing(VIR_ERR_NO_DOMAIN);
    when(connect.domainLookupByName(WEB)).thenThrow(absent);
    doThrow(failure("busy")).when(logs).delete(0);
    plan(server(WEB, extra("data"), extra("logs")));

    harmonia.reconcile(1);

    verify(data).delete(0);
    verify(logs).delete(0);
    assertThat(harmonia.failures()).isOne();
    assertThat(report())
        .containsSubsequence(
            "create failed: definition refused", path(DATA) + DELETED, path("web-01-logs") + KEPT)
        .doesNotContain(path(DATA) + KEPT, path("web-01-logs") + DELETED, path(WEB));
  }

  @Test
  void failedRollbackReportsManualCleanupAndPreservesTheCreationError() throws Exception {
    reused(WEB);
    StorageVol data = blank(DATA);
    rejectDefinition();
    LibvirtException absent = missing(VIR_ERR_NO_DOMAIN);
    when(connect.domainLookupByName(WEB)).thenThrow(absent);
    doThrow(failure("busy")).when(data).delete(0);
    plan(server(WEB, extra("data")));

    harmonia.reconcile(1);

    InOrder order = inOrder(connect, data);
    order.verify(connect).domainLookupByName(WEB);
    order.verify(data).delete(0);
    order.verify(data).free();
    assertThat(harmonia.failures()).isOne();
    assertThat(report())
        .containsSubsequence("create failed: definition refused", path(DATA) + KEPT)
        .doesNotContain(DELETED, path(WEB));
    assertThat(CloudInitServer.unfinished()).isEmpty();
  }

  @Test
  void refusedJoinReportsTheIdAndContinuesWithTheNextCandidate() throws Exception {
    Domain first = unmanaged("legacy");
    Domain second = unmanaged("web-02");
    doThrow(failure("read only"))
        .when(first)
        .setMetadata(anyInt(), anyString(), anyString(), anyString(), anyInt());
    Server web = server(WEB);
    web.setName("legacy");
    plan(server("web-02"), web);
    assertThat(harmonia.unjoined()).containsExactly(WEB, "web-02");

    harmonia.join(1);

    InOrder order = inOrder(connect, first, second);
    order.verify(connect).domainLookupByName("legacy");
    order
        .verify(first)
        .setMetadata(
            eq(Domain.MetadataType.ELEMENT),
            contains("<serverId>web-01</serverId>"),
            eq("mnem"),
            eq(XmlUtil.MNEM_NS),
            eq(Domain.ModificationImpact.CONFIG));
    order.verify(first).free();
    order.verify(connect).domainLookupByName("web-02");
    order
        .verify(second)
        .setMetadata(anyInt(), contains("state='adopted'"), anyString(), anyString(), anyInt());
    assertThat(report())
        .containsSubsequence(
            "join: 1, skipped: 1", "· web-01  (join failed (run with -v for details))", "+ web-02");
    assertThat(harmonia.failures()).isOne();
  }

  @Test
  void joinWithNoUnmanagedDomainsDoesNotCreateOrReportAnything() throws Exception {
    plan(server(WEB));
    clearInvocations(connect);

    harmonia.join(2);

    verifyNoInteractions(connect, pool);
    assertThat(harmonia.unjoined()).isEmpty();
    assertThat(report()).isEmpty();
    assertThat(harmonia.failures()).isZero();
  }
}
