package com.mnemosyne.app.libvirt;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.libvirt.Error.ErrorNumber.VIR_ERR_NO_DOMAIN;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.utils.XmlUtil;
import org.junit.jupiter.api.Test;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.DomainRename;
import org.libvirt.LibvirtException;

class DomainRenamerTest {
  private static final String UUID = "11111111-2222-3333-4444-555555555555";
  private static final String XML =
      HarmoniaTestHost.managedXml("web").replace("<domain>", "<domain><uuid>" + UUID + "</uuid>");
  private static final DomainState EXPECTED = XmlUtil.getShortState(XML).withRuntime(true, false);

  private final Connect connect = mock(Connect.class);
  private final Domain original = mock(Domain.class);
  private final Domain restart = mock(Domain.class);
  private final DomainRename rename = mock(DomainRename.class);
  private final DomainOps.OfflineUpdate update = mock(DomainOps.OfflineUpdate.class);
  private final DomainOps ops = new DomainOps(connect);

  private void runningDomain() throws LibvirtException {
    when(connect.domainLookupByUUIDString(UUID)).thenReturn(original, restart);
    var missing = HarmoniaTestHost.missing(VIR_ERR_NO_DOMAIN);
    when(connect.domainLookupByName("target")).thenThrow(missing);
    when(original.getXMLDesc(Domain.XMLFlags.INACTIVE)).thenReturn(XML);
    when(original.isPersistent()).thenReturn(1);
    when(original.isActive()).thenReturn(1, 1, 0);
    when(restart.getXMLDesc(Domain.XMLFlags.INACTIVE)).thenReturn(XML);
  }

  @Test
  void requiresThePlannedUuidBeforeAnyLookup() {
    var missing = XmlUtil.getShortState(HarmoniaTestHost.managedXml("web"));
    assertThatThrownBy(() -> ops.renameDomain(missing, "target", true, update))
        .hasMessage("Missing planned UUID for 'web'");
    verifyNoInteractions(connect, update);
  }

  @Test
  void leavesTransientDomainsRunning() throws Exception {
    runningDomain();
    when(original.isPersistent()).thenReturn(0);
    assertThatThrownBy(() -> ops.renameDomain(EXPECTED, "target", true, update))
        .hasMessage("Cannot rename transient domain 'web'");
    verify(original, never()).shutdown();
    verify(original).free();
    verifyNoInteractions(restart, update);
  }

  @Test
  void checksTheConfigurationAgainAfterShutdownBeforeRenaming() throws Exception {
    runningDomain();
    when(original.getAutostart()).thenReturn(false, true);
    try (var binding = mockStatic(DomainRename.class)) {
      binding.when(DomainRename::prepare).thenReturn(rename);
      assertThatThrownBy(() -> ops.renameDomain(EXPECTED, "target", true, update))
          .hasMessage("Configuration of 'web' changed - run --plan again");
    }
    var order = inOrder(original, restart);
    order.verify(original).getAutostart();
    order.verify(original).shutdown();
    order.verify(original).getAutostart();
    order.verify(restart).create();
    order.verify(restart).free();
    order.verify(original).free();
    verifyNoInteractions(rename, update);
  }

  @Test
  void failedRenameRestartsTheOriginalNameAndKeepsTheFirstFailure() throws Exception {
    runningDomain();
    var failure = new IllegalStateException("rename failed");
    var recovery = new IllegalStateException("restart failed");
    doThrow(failure).when(rename).apply(original, "target");
    doThrow(recovery).when(restart).create();
    try (var binding = mockStatic(DomainRename.class)) {
      binding.when(DomainRename::prepare).thenReturn(rename);
      assertThatThrownBy(() -> ops.renameDomain(EXPECTED, "target", true, update))
          .isSameAs(failure)
          .hasSuppressedException(recovery);
    }
    verifyNoInteractions(update);
    verify(restart).free();
    verify(original).free();
  }

  @Test
  void failedStartAfterTheUpdateIsNotRetried() throws Exception {
    runningDomain();
    when(restart.getXMLDesc(Domain.XMLFlags.INACTIVE))
        .thenReturn(XML.replace("<name>web</name>", "<name>target</name>"));
    var failure = HarmoniaTestHost.failure("start failed");
    doThrow(failure).when(restart).create();
    try (var binding = mockStatic(DomainRename.class)) {
      binding.when(DomainRename::prepare).thenReturn(rename);
      assertThatThrownBy(() -> ops.renameDomain(EXPECTED, "target", true, update))
          .isSameAs(failure);
    }
    var order = inOrder(original, rename, update, restart);
    order.verify(original).shutdown();
    order.verify(rename).apply(original, "target");
    order.verify(update).apply(any());
    order.verify(restart).create();
    order.verify(restart).free();
    order.verify(original).free();
    verify(restart, times(1)).create();
  }
}
