package com.mnemosyne.app.utils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mnemosyne.app.exception.XmlParseException;
import com.mnemosyne.app.model.DomainState;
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
}
