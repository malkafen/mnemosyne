package com.mnemosyne.app.model;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mnemosyne.app.exception.TemplateException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;

abstract class ServerTemplateFixture {
  static final String DOMAIN =
      """
      <domain xmlns:mnem='https://mnemosyne.dev/schema/v1'>
        <name/>
        <memory/>
        <vcpu/>
        <metadata><mnem:mnemosyne><mnem:serverId/></mnem:mnemosyne></metadata>
        <sysinfo><system><entry name='serial'/></system></sysinfo>
        <devices>
          <disk device='cdrom'><source file='tools.iso'/><target dev='sda'/></disk>
          <disk device='disk'><source file=''/><target dev='vda'/></disk>
          <interface><source network=''/></interface>
        </devices>
      </domain>
      """;
  static final String SERIAL = "<entry name='serial'/>";
  static final String DISK_SOURCE = "<source file=''/>";
  static final String BACKING_STORE =
      "<backingStore type='file'><source file='/images/base.qcow2'/></backingStore>";
  static final String INTERFACE = "<interface><source network=''/></interface>";
  static final String NO_INIT = "No init marker with a token for server 'web-01'";
  static final String NO_PATH = "No provisioned volume for extra disk 'data' of server 'web-01'";

  @TempDir Path dir;
  final Server server = new Server();
  final Templates templates = new Templates();
  final ExtraDisk data = new ExtraDisk();
  Path domain;
  Path volume;

  @BeforeEach
  void setUp() throws IOException {
    domain = Files.writeString(dir.resolve("domain.xml"), DOMAIN);
    volume = dir.resolve("volume.xml");
    templates.setServerTmpl(domain.toString());
    templates.setVolTmpl(volume.toString());
    server.setTemplates(templates);
    server.setName("web-01");
    server.setId("node-17");
    server.setCpu(2);
    server.setRam(2048);
    server.setIp("192.0.2.10/24");
    server.setMetaUrl("https://example.com/seed");
    server.setInit(
        new InitMarker(
            "pending", "0123456789abcdef0123456789abcdef", "2026-09-25T10:00:00Z", null));
    server.setVolPath("/images/web-01.qcow2");
    data.setName("data");
    data.setSize(40);
    data.setPool("default");
    server.setExtraDisks(List.of(data));
    server.getExtraVolPaths().put("data", "/images/web-01-data.qcow2");
  }

  static void assertMissing(ThrowingCallable build, Path template, String element) {
    assertThatThrownBy(build)
        .isExactlyInstanceOf(TemplateException.class)
        .hasMessage(
            "Template '" + template + "' has no " + element + " to fill in for server 'web-01'");
  }
}
