package com.mnemosyne.app.libvirt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.model.Preflight;
import com.mnemosyne.app.model.Preflight.Problem;
import com.mnemosyne.app.model.Server;
import org.junit.jupiter.api.Test;
import org.libvirt.Domain;
import org.libvirt.Error;
import org.libvirt.LibvirtException;
import org.libvirt.Network;
import org.libvirt.StoragePool;
import org.mockito.InOrder;

class HarmoniaPreflightOrderTest extends HarmoniaTestHost {
  @Test
  void withoutAPlanAllChecksAndActionsAreSilent() {
    assertThat(harmonia.preflight().ok()).isTrue();
    assertThat(harmonia.joinPreflight().ok()).isTrue();
    assertThat(harmonia.pendingInit()).isEmpty();
    assertThat(harmonia.unjoined()).isEmpty();
    assertThat(harmonia.hasPendingStop()).isFalse();

    harmonia.join(2);
    harmonia.reconcile(2);
    harmonia.settle(2);

    verifyNoInteractions(connect, pool);
    assertThat(report()).isEmpty();
    assertThat(harmonia.failures()).isZero();
  }

  @Test
  void noCreationOrAttachmentStillChecksLocalBlockersWithoutMoreHostCalls() throws Exception {
    Domain d =
        existing(
            "web-01", managedXml("web-01").replace("state='finished'", "state='invalid'"), true);
    volume("web-01");
    Server web = server("web-01");
    web.setCpu(4);
    web.setTemplates(null);
    plan(web);
    clearInvocations(connect, d);

    assertThat(harmonia.preflight().blockers("web-01"))
        .containsExactly(
            "domain 'web-01' has an unknown init state 'invalid' in <mnem:init> - fix it with 'virsh metadata' or remove the domain by hand");
    assertThat(harmonia.joinPreflight().ok()).isTrue();
    verifyNoInteractions(connect, d, pool);
  }

  @Test
  void attachmentChecksItsPoolsWithoutLookingUpImagesOrNetworksAndSkipsPendingGuests()
      throws Exception {
    existing("web-01", managedXml("web-01"), true);
    volume("web-01");
    Server attach = server("web-01", extra("data"));
    attach.getExtraDisks().get(0).setPool("fast");
    when(pool.isActive()).thenReturn(1);
    when(pool.getXMLDesc(0)).thenReturn("<pool><target><path>/images</path></target></pool>");
    LibvirtException unavailable = failure("offline");
    when(connect.storagePoolLookupByName("fast")).thenThrow(unavailable);
    for (String name : new String[] {"web-03", "web-02"}) {
      existing(name, managedXml(name).replace("state='finished'", "state='pending'"), true);
      volume(name);
    }
    Server pending = server("web-02", extra("logs"));
    pending.setPool("other");
    plan(server("web-03"), pending, attach);
    clearInvocations(connect);

    Preflight result = harmonia.preflight();

    assertThat(harmonia.pendingInit()).containsExactly("web-02", "web-03");
    assertThat(result.blockers("web-01")).containsExactly("pool 'fast' not found on the host");
    assertThat(result.blockers("web-02")).isEmpty();
    InOrder order = inOrder(connect);
    order.verify(connect).storagePoolLookupByName("default");
    order.verify(connect).storagePoolLookupByName("fast");
    verifyNoMoreInteractions(connect);
    verify(pool, never()).storageVolLookupByName(anyString());
  }

  private void planSharedResources(StoragePool fast, StoragePool offline) throws Exception {
    when(connect.storagePoolLookupByName("fast")).thenReturn(fast);
    when(connect.storagePoolLookupByName("offline")).thenReturn(offline);
    for (StoragePool p : new StoragePool[] {pool, fast}) {
      when(p.isActive()).thenReturn(1);
      when(p.getXMLDesc(0)).thenReturn("<pool/>");
    }
    var base = reused("base");
    when(fast.storageVolLookupByName(BASE)).thenReturn(base);
    reused("web-01");
    reused("web-02");
    var fastRoot = volume("web-03");
    when(fast.storageVolLookupByName("web-03.qcow2")).thenReturn(fastRoot);
    reused("web-05");
    reused("alternate");
    Network other = mock(Network.class);
    Network network = mock(Network.class);
    when(connect.networkLookupByName("other")).thenReturn(other);
    when(connect.networkLookupByName("default")).thenReturn(network);
    Server a = server("web-01", extra("data"));
    a.getExtraDisks().get(0).setPool("fast");
    Server b = server("web-02");
    Server c = server("web-03");
    c.setPool("fast");
    c.setNetwork("other");
    Server d = server("web-04");
    d.setPool("offline");
    d.setVolLookup("unavailable.qcow2");
    Server e = server("web-05");
    e.setVolLookup("alternate.qcow2");
    plan(e, d, c, b, a);
  }

  @Test
  void sharedResourcesAreCheckedOncePerPoolImagePairAndNetworkInFirstUseOrder() throws Exception {
    StoragePool fast = mock(StoragePool.class);
    StoragePool offline = mock(StoragePool.class);
    planSharedResources(fast, offline);

    Preflight result = harmonia.preflight();

    InOrder order = inOrder(connect, pool, fast, offline);
    order.verify(connect).storagePoolLookupByName("default");
    order.verify(pool).getXMLDesc(0);
    order.verify(connect).storagePoolLookupByName("fast");
    order.verify(fast).getXMLDesc(0);
    order.verify(connect).storagePoolLookupByName("offline");
    order.verify(offline).isActive();
    order.verify(connect).storagePoolLookupByName("default");
    order.verify(pool).storageVolLookupByName(BASE);
    order.verify(pool).storageVolLookupByName("web-01.qcow2");
    order.verify(pool).storageVolLookupByName("web-02.qcow2");
    order.verify(connect).storagePoolLookupByName("fast");
    order.verify(fast).storageVolLookupByName(BASE);
    order.verify(fast).storageVolLookupByName("web-03.qcow2");
    order.verify(connect).storagePoolLookupByName("default");
    order.verify(pool).storageVolLookupByName("alternate.qcow2");
    order.verify(pool).storageVolLookupByName("web-05.qcow2");
    order.verify(connect).networkLookupByName("default");
    order.verify(connect).networkLookupByName("other");
    verify(connect, times(6)).storagePoolLookupByName(anyString());
    verify(connect, times(2)).networkLookupByName(anyString());
    verify(pool, times(5)).storageVolLookupByName(anyString());
    verify(fast, times(2)).storageVolLookupByName(anyString());
    verify(offline, never()).storageVolLookupByName(anyString());
    assertThat(result.getProblems().keySet())
        .extracting(Problem::resource)
        .containsExactly("pool 'offline'", "network 'default'", "network 'other'");
    assertThat(
            result
                .getProblems()
                .get(
                    new Problem("network 'default'", "not running; start it with virsh net-start")))
        .containsExactly("web-01", "web-02", "web-04", "web-05");
  }

  @Test
  void rootSizeChecksRejectFractionalGiBAndUnreadableVolumesOnlyForAffectedServers()
      throws Exception {
    when(pool.isActive()).thenReturn(1);
    when(pool.getXMLDesc(0)).thenReturn("<pool/>");
    reused("base");
    var larger = reused("web-01");
    larger.getInfo().capacity += 1;
    var unreadable = reused("web-02");
    LibvirtException disappeared = missing(Error.ErrorNumber.VIR_ERR_NO_STORAGE_VOL);
    when(unreadable.getInfo()).thenThrow(disappeared);
    reused("web-03");
    Network network = mock(Network.class);
    when(network.isActive()).thenReturn(1);
    when(connect.networkLookupByName("default")).thenReturn(network);
    plan(server("web-01"), server("web-02"), server("web-03"));

    Preflight preflight = harmonia.preflight();
    assertThat(preflight.blockers("web-01").toString()).contains("10737418241 bytes", "10G");
    assertThat(preflight.blockers("web-02").toString()).contains("not found");
    assertThat(preflight.blockers("web-03")).isEmpty();
    verify(larger).free();
    verify(unreadable).free();
  }

  private void planConflictingChanges(String reserved, String absent) throws Exception {
    Server rename = server("web-01", extra("logs"));
    rename.setName("taken");
    rename.setDisk(20);
    existing("web-01", managedXml("web-01", "logs"), true);
    volume("web-01");
    volume("web-01-logs");
    unmanaged("taken");

    Server unknown = server("web-02");
    existing("web-02", managedXml("web-02").replace("<mnem:init state='finished'/>", ""), true);
    volume("web-02").getInfo().capacity = 20 * GIB;

    unmanaged(reserved);
    Server attach = server("db-01", extra("data"));
    existing("db-01", managedXml("db-01"), true);
    volume("db-01");
    Server create = server("db-01-data", extra("scratch"));
    create.setTemplates(null);
    create.getExtraDisks().get(0).setPool("missing");
    existing("holder", managedXml("holder").replace(path("holder"), path("db-01-data")), true);
    volume("db-01-data");
    when(pool.isActive()).thenReturn(1);
    when(pool.getXMLDesc(0)).thenReturn("<pool><target><path>/images</path></target></pool>");
    LibvirtException missingImage = missing(Error.ErrorNumber.VIR_ERR_NO_STORAGE_VOL);
    when(pool.storageVolLookupByName(BASE)).thenThrow(missingImage);
    LibvirtException unavailable = failure("unavailable");
    when(connect.storagePoolLookupByName("missing")).thenThrow(unavailable);
    when(connect.networkLookupByName("default")).thenThrow(unavailable);
    plan(unknown, create, attach, rename, server(absent), server(reserved));
  }

  @Test
  void problemsRunFromRenameAndLocalChecksThroughHostResourcesToCollisionsAndOwnership()
      throws Exception {
    String reserved = "sb-" + "a".repeat(32);
    String absent = "sb-" + "b".repeat(32);
    planConflictingChanges(reserved, absent);

    Preflight result = harmonia.preflight();

    String field = "name of 'web-01'";
    String reason = "is reserved for sandbox VMs (sb-<32 hex>) - choose another name";
    Problem held = new Problem("name '" + reserved + "'", reason);
    Problem collision =
        new Problem(
            "volume 'db-01-data.qcow2'", "planned by more than one server: db-01-data, db-01");
    Problem ownership =
        new Problem("volume 'db-01-data.qcow2'", "already attached to domain 'holder'");
    assertThat(result.getProblems().keySet())
        .containsExactly(
            new Problem(
                field,
                "Apply the VM rename and disk growth in separate runs; keep existing disk sizes for the rename"),
            new Problem(field, "'taken' is already in use - choose a free name"),
            new Problem(field, "set disk serial 'logs' before renaming"),
            new Problem(
                "root disk of 'web-02'",
                "20G on the host, 10G in the inventory; a disk is never shrunk - put 20G back in the inventory"),
            new Problem(
                "domain 'web-02'",
                "has no <mnem:init>, so whether it was ever initialized cannot be told - fix it with 'virsh metadata' or remove the domain by hand"),
            held,
            new Problem("name '" + absent + "'", reason),
            new Problem("templates", "not configured"),
            new Problem("pool 'missing'", "not found on the host"),
            new Problem("image 'base.qcow2'", "not found in pool 'default'"),
            new Problem("network 'default'", "not found on the host"),
            collision,
            ownership);
    assertThat(result.getProblems().get(collision)).containsExactly("db-01-data", "db-01");
    assertThat(result.getProblems().get(ownership)).containsExactly("db-01-data", "db-01");
    assertThat(harmonia.joinPreflight().getProblems().keySet()).containsExactly(held);
    InOrder order = inOrder(connect, pool);
    order.verify(connect).storagePoolLookupByName("missing");
    order.verify(pool).storageVolLookupByName(BASE);
    order.verify(pool).refresh(0);
    order.verify(pool).storageVolLookupByName(BASE);
    order.verify(connect).networkLookupByName("default");
    verify(connect).listAllDomains(0);
  }
}
