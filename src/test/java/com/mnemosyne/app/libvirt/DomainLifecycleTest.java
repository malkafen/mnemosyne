package com.mnemosyne.app.libvirt;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class DomainLifecycleTest {
  @Mock Connect connect;
  @Mock Domain domain;

  @Test
  void renameTimeoutNeverDestroysAnUnresponsiveGuest() throws Exception {
    when(domain.isActive()).thenReturn(1);
    assertThatThrownBy(() -> DomainLifecycle.shutdownForRename(domain, "web", 0))
        .hasMessageContaining("rename cancelled");
    verify(domain).shutdown();
    verify(domain, never()).destroy();
  }

  @Test
  void startDomain_bootsDomainAndFreesHandle() throws LibvirtException {
    when(connect.domainLookupByName("web-01")).thenReturn(domain);
    DomainOps domainOps = new DomainOps(connect);
    domainOps.startDomain("web-01");
    verify(domain).create();
    verify(domain).free();
  }

  @Test
  void shutdownDomain_inactiveDomain_asksForNothing() throws LibvirtException {
    when(connect.domainLookupByName("web-01")).thenReturn(domain);
    when(domain.isActive()).thenReturn(0);
    DomainOps domainOps = new DomainOps(connect);
    domainOps.shutdownDomain("web-01");
    verify(domain, never()).shutdown();
    verify(domain, never()).destroy();
    verify(domain).free();
  }

  @Test
  void shutdownDomain_guestStopsInTime_isNotDestroyed() throws LibvirtException {
    when(connect.domainLookupByName("web-01")).thenReturn(domain);
    when(domain.isActive()).thenReturn(1, 0);
    DomainOps domainOps = new DomainOps(connect);
    domainOps.shutdownDomain("web-01");
    verify(domain).shutdown();
    verify(domain, never()).destroy();
    verify(domain).free();
  }

  @Test
  void updateAutostart_setsFlagAndFreesHandle() throws LibvirtException {
    when(connect.domainLookupByName("web-01")).thenReturn(domain);
    DomainOps domainOps = new DomainOps(connect);
    domainOps.updateAutostart("web-01", true);
    verify(domain).setAutostart(true);
    verify(domain).free();
  }

  @Test
  void setupDomain_autostartFails_undefinesTheDomainItJustDefined() throws LibvirtException {
    when(connect.domainDefineXML(anyString())).thenReturn(domain);
    when(connect.domainLookupByName("web-01")).thenReturn(domain);
    LibvirtException boom = mock(LibvirtException.class);
    doThrow(boom).when(domain).setAutostart(true);
    DomainOps domainOps = new DomainOps(connect);
    DomainOps.DomainSpec spec = new DomainOps.DomainSpec("web-01", "<domain/>", true, true);
    assertThatThrownBy(() -> domainOps.setupDomain(spec)).isSameAs(boom);
    verify(domain).undefine();
    verify(domain, never()).create();
  }
}
