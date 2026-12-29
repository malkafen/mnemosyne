package com.mnemosyne.app.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mnemosyne.app.exception.XmlParseException;
import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.InitMarker;
import org.junit.jupiter.api.Test;
import org.xml.sax.SAXException;

class DomainStateXmlTest {

  @Test
  void foreignMetadataDoesNotClaimTheDomainOrItsDisks() {
    DomainState state =
        XmlUtil.getShortState(
            """
            <domain>
              <name> guest </name><uuid>domain-id</uuid>
              <vcpu> 2 </vcpu><cpu mode='custom'/><memory>2048</memory>
              <metadata>
                <mnemosyne xmlns='urn:other'>
                  <disk path='/images/data'/><init state='finished'/>
                </mnemosyne>
              </metadata>
              <devices><disk device='disk'><source file='/images/data'/></disk></devices>
            </domain>
            """);

    assertThat(state.name()).isEqualTo("guest");
    assertThat(state.cpu()).isEqualTo(2);
    assertThat(state.cpuMode()).isEqualTo("custom");
    assertThat(state.ram()).isEqualTo(2);
    assertThat(state.uuid()).isNull();
    assertThat(state.init()).isNull();
    assertThat(state.diskPaths()).containsExactly("/images/data");
    assertThat(state.ownedPaths()).isEmpty();
  }

  @Test
  void readsTheDomainUuidAndTrimsMetadataRegardlessOfPrefix() {
    DomainState state =
        XmlUtil.getShortState(
            """
            <domain>
              <name>guest</name><vcpu>2</vcpu><memory>2048</memory>
              <metadata>
                <mnemosyne xmlns='https://mnemosyne.dev/schema/v1'>
                  <uuid>metadata-id</uuid><serverId> web-01 </serverId>
                  <specVersion> 1 </specVersion><managedBy> mnemosyne </managedBy>
                </mnemosyne>
              </metadata>
              <uuid> domain-id </uuid>
            </domain>
            """);

    assertThat(state.uuid()).isEqualTo("domain-id");
    assertThat(state.serverId()).isEqualTo("web-01");
    assertThat(state.specVersion()).isEqualTo("1");
    assertThat(state.managedBy()).isEqualTo("mnemosyne");
  }

  @Test
  void invalidCpuCountFailsBeforeInvalidMemory() {
    assertThatThrownBy(
            () ->
                XmlUtil.getShortState(
                    "<domain><vcpu>bad-cpu</vcpu><memory>bad-ram</memory></domain>"))
        .isInstanceOf(NumberFormatException.class)
        .hasMessageContaining("bad-cpu");
  }

  @Test
  void malformedDomainKeepsItsParseError() {
    assertThatThrownBy(() -> XmlUtil.getShortState("<domain>"))
        .isInstanceOf(XmlParseException.class)
        .hasMessage("Failed to parse domain XML")
        .hasCauseInstanceOf(SAXException.class);
  }

  @Test
  void getShortState_marksTheDisksListedInMnemDisksAsOwned() {
    String xml =
        """
        <domain type='kvm'>
          <name>web-01</name>
          <metadata>
            <mnem:mnemosyne xmlns:mnem="https://mnemosyne.dev/schema/v1">
              <mnem:managedBy>mnemosyne</mnem:managedBy>
              <mnem:serverId>web-01</mnem:serverId>
              <mnem:disks>
                <mnem:disk path='/img/web-01.qcow2'/>
                <mnem:disk path='/img/web-01-cache.qcow2'/>
              </mnem:disks>
            </mnem:mnemosyne>
          </metadata>
          <memory unit='KiB'>2097152</memory>
          <vcpu>2</vcpu>
          <devices>
            <disk type='file' device='disk'>
              <source file='/img/web-01.qcow2'/><target dev='vda'/>
            </disk>
            <disk type='file' device='disk'>
              <source file='/img/handmade.qcow2'/><target dev='vdb'/>
            </disk>
          </devices>
        </domain>
        """;

    DomainState s = XmlUtil.getShortState(xml);

    assertThat(s.ownedPaths()).containsExactly("/img/web-01.qcow2");
    assertThat(s.detachedOwned()).containsExactly("/img/web-01-cache.qcow2");
    assertThat(s.disks()).hasSize(2);
  }

  @Test
  void getShortState_readsMnemReusedDisks_andNeverTakesAReusedVolumeForOwned() {
    // A path on both lists can only come from a hand edit; keeping the volume is the mistake that
    // can be undone, so reused wins.
    String xml =
        """
        <domain type='kvm'>
          <name>web-01</name>
          <metadata>
            <mnem:mnemosyne xmlns:mnem="https://mnemosyne.dev/schema/v1">
              <mnem:managedBy>mnemosyne</mnem:managedBy>
              <mnem:serverId>web-01</mnem:serverId>
              <mnem:disks>
                <mnem:disk path='/img/web-01.qcow2'/>
                <mnem:disk path='/img/web-01-data.qcow2'/>
              </mnem:disks>
              <mnem:reused-disks>
                <mnem:volume path='/img/web-01-data.qcow2'/>
                <mnem:volume path='/img/web-01-old.qcow2'/>
              </mnem:reused-disks>
            </mnem:mnemosyne>
          </metadata>
          <memory unit='KiB'>2097152</memory>
          <vcpu>2</vcpu>
          <devices>
            <disk type='file' device='disk'>
              <source file='/img/web-01.qcow2'/><target dev='vda'/>
            </disk>
            <disk type='file' device='disk'>
              <source file='/img/web-01-data.qcow2'/><target dev='vdb'/>
            </disk>
          </devices>
        </domain>
        """;

    DomainState s = XmlUtil.getShortState(xml);

    assertThat(s.ownedPaths()).containsExactly("/img/web-01.qcow2");
    assertThat(s.reusedPaths()).containsExactly("/img/web-01-data.qcow2", "/img/web-01-old.qcow2");
    assertThat(s.detachedReused()).containsExactly("/img/web-01-old.qcow2");
    assertThat(s.detachedOwned()).isEmpty();
  }

  @Test
  void getShortState_readsMnemInit_asItIs() {
    String xml =
        """
        <domain type='kvm'>
          <name>web-01</name>
          <metadata>
            <mnem:mnemosyne xmlns:mnem="https://mnemosyne.dev/schema/v1">
              <mnem:managedBy>mnemosyne</mnem:managedBy>
              <mnem:serverId>web-01</mnem:serverId>
              <mnem:init state='finished' token='ab12' created='2026-09-25T10:00:03Z'
                         finished='2026-09-25T10:04:41Z'/>
            </mnem:mnemosyne>
          </metadata>
          <memory unit='KiB'>2097152</memory>
          <vcpu>2</vcpu>
        </domain>
        """;

    DomainState s = XmlUtil.getShortState(xml);

    assertThat(s.init())
        .isEqualTo(
            new InitMarker("finished", "ab12", "2026-09-25T10:00:03Z", "2026-09-25T10:04:41Z"));
  }

  @Test
  void getShortState_noMnemInit_isNull_notAssumed() {
    String xml =
        """
        <domain type='kvm'>
          <name>web-01</name>
          <metadata>
            <mnem:mnemosyne xmlns:mnem="https://mnemosyne.dev/schema/v1">
              <mnem:managedBy>mnemosyne</mnem:managedBy>
              <mnem:serverId>web-01</mnem:serverId>
            </mnem:mnemosyne>
          </metadata>
          <memory unit='KiB'>2097152</memory>
          <vcpu>2</vcpu>
        </domain>
        """;

    assertThat(XmlUtil.getShortState(xml).init()).isNull();
  }
}
