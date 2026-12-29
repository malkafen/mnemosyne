package com.mnemosyne.app.model;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mnemosyne.app.exception.TemplateException;
import com.mnemosyne.app.exception.XmlParseException;
import java.io.IOException;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class DomainErrorOrderTest extends ServerTemplateFixture {
  @Test
  void namePrecedesMemory() throws IOException {
    Files.writeString(domain, DOMAIN.replace("<name/>", "").replace("<memory/>", ""));
    assertMissing(server::buildServerXml, domain, "<name>");
  }

  @ParameterizedTest
  @ValueSource(strings = {"<vcpu/>", ""})
  void missingMemoryIsReportedBeforeVcpu(String vcpu) throws IOException {
    Files.writeString(domain, DOMAIN.replace("<memory/>", "").replace("<vcpu/>", vcpu));
    assertThatThrownBy(server::buildServerXml)
        .isExactlyInstanceOf(XmlParseException.class)
        .hasMessage("Element not found: <memory>");
  }

  @Test
  void vcpuPrecedesServerId() throws IOException {
    Files.writeString(domain, DOMAIN.replace("<vcpu/>", "").replace("<mnem:serverId/>", ""));
    assertMissing(server::buildServerXml, domain, "<vcpu>");
  }

  @Test
  void serverIdPrecedesInit() throws IOException {
    server.setInit(null);
    Files.writeString(domain, DOMAIN.replace("<mnem:serverId/>", ""));
    assertMissing(server::buildServerXml, domain, "<{https://mnemosyne.dev/schema/v1}serverId>");
  }

  @Test
  void initPrecedesSerial() throws IOException {
    server.setInit(null);
    Files.writeString(domain, DOMAIN.replace(SERIAL, ""));
    assertThatThrownBy(server::buildServerXml)
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessage(NO_INIT);
  }

  @Test
  void serialPrecedesDiskSource() throws IOException {
    Files.writeString(domain, DOMAIN.replace(SERIAL, "").replace(DISK_SOURCE, ""));
    assertMissing(server::buildServerXml, domain, "<sysinfo> <entry name='serial'>");
  }

  @Test
  void diskSourcePrecedesExtraDisks() throws IOException {
    server.getExtraVolPaths().clear();
    Files.writeString(domain, DOMAIN.replace(DISK_SOURCE, ""));
    assertMissing(server::buildServerXml, domain, "<source> inside <disk device='disk'>");
  }

  @Test
  void extraDisksPrecedeInterface() throws IOException {
    server.getExtraVolPaths().clear();
    Files.writeString(domain, DOMAIN.replace(INTERFACE, ""));
    assertThatThrownBy(server::buildServerXml)
        .isExactlyInstanceOf(TemplateException.class)
        .hasMessage(NO_PATH);
  }
}
