package com.mnemosyne.app.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.mnemosyne.app.exception.TemplateException;
import com.mnemosyne.app.exception.XmlParseException;
import com.mnemosyne.app.utils.XmlUtil;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.xml.sax.SAXParseException;

class ServerTemplateErrorTest {
  private static final String DOMAIN =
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
  private static final String SERIAL = "<entry name='serial'/>";
  private static final String DISK_SOURCE = "<source file=''/>";
  private static final String BACKING_STORE =
      "<backingStore type='file'><source file='/images/base.qcow2'/></backingStore>";
  private static final String INTERFACE = "<interface><source network=''/></interface>";
  private static final String NO_INIT = "No init marker with a token for server 'web-01'";
  private static final String NO_PATH =
      "No provisioned volume for extra disk 'data' of server 'web-01'";

  @TempDir Path dir;
  private final Server server = new Server();
  private final Templates templates = new Templates();
  private final ExtraDisk data = new ExtraDisk();
  private Path domain;
  private Path volume;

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

  @Test
  void missingXmlKeepsTheFileError() {
    Path missing = dir.resolve("missing.xml");
    templates.setServerTmpl(missing.toString());
    assertThatThrownBy(server::buildServerXml)
        .isExactlyInstanceOf(XmlParseException.class)
        .hasMessage("Failed to load XML template: " + missing)
        .hasCauseInstanceOf(FileNotFoundException.class);
    assertThatThrownBy(server::buildVolumeXml)
        .isExactlyInstanceOf(XmlParseException.class)
        .hasMessage("Failed to load XML template: " + volume)
        .hasCauseInstanceOf(FileNotFoundException.class);
  }

  @Test
  void malformedXmlKeepsTheParseError() throws IOException {
    Files.writeString(domain, "<domain>");
    assertThatThrownBy(server::buildServerXml)
        .isExactlyInstanceOf(XmlParseException.class)
        .hasMessage("Failed to load XML template: " + domain)
        .hasCauseInstanceOf(SAXParseException.class);
  }

  private static void assertMissing(ThrowingCallable build, Path template, String element) {
    assertThatThrownBy(build)
        .isExactlyInstanceOf(TemplateException.class)
        .hasMessage(
            "Template '" + template + "' has no " + element + " to fill in for server 'web-01'");
  }

  @ParameterizedTest
  @ValueSource(strings = {"name", "capacity"})
  void volumeMissingRequiredElement(String tag) throws IOException {
    Files.writeString(volume, "<volume><name/><capacity/></volume>".replace("<" + tag + "/>", ""));
    assertMissing(server::buildVolumeXml, volume, "<" + tag + ">");
    assertMissing(() -> server.buildExtraVolumeXml(data), volume, "<" + tag + ">");
  }

  static Stream<Arguments> missingDomainElements() {
    return Stream.of(
        Arguments.of("<name/>", "<name>"),
        Arguments.of("<vcpu/>", "<vcpu>"),
        Arguments.of("<mnem:serverId/>", "<{https://mnemosyne.dev/schema/v1}serverId>"),
        Arguments.of(SERIAL, "<sysinfo> <entry name='serial'>"),
        Arguments.of(
            "<disk device='disk'><source file=''/><target dev='vda'/></disk>",
            "<disk device='disk'>"),
        Arguments.of(DISK_SOURCE, "<source> inside <disk device='disk'>"),
        Arguments.of("<target dev='vda'/>", "<target> inside <disk device='disk'>"),
        Arguments.of(INTERFACE, "<interface>"),
        Arguments.of("<source network=''/>", "<source> inside <interface>"));
  }

  @ParameterizedTest
  @MethodSource("missingDomainElements")
  void domainMissingRequiredElement(String remove, String expected) throws IOException {
    Files.writeString(domain, DOMAIN.replace(remove, ""));
    assertMissing(server::buildServerXml, domain, expected);
  }

  @Test
  void backingStoreCannotSupplyTheRootDiskSource() throws IOException {
    server.setExtraDisks(List.of());
    Files.writeString(domain, DOMAIN.replace(DISK_SOURCE, BACKING_STORE));

    assertMissing(server::buildServerXml, domain, "<source> inside <disk device='disk'>");
  }

  @Test
  void rootDiskSourceMayFollowTheBackingStore() throws IOException {
    Files.writeString(domain, DOMAIN.replace(DISK_SOURCE, BACKING_STORE + DISK_SOURCE));

    String xml = server.buildServerXml();

    assertThat(xml).containsOnlyOnce("/images/base.qcow2");
    assertThat(XmlUtil.diskPaths(xml))
        .containsExactly("/images/web-01.qcow2", "/images/web-01-data.qcow2");
  }

  @Test
  void otherEntriesCannotStandInForSerial() throws IOException {
    Files.writeString(
        domain, DOMAIN.replace(SERIAL, "<entry name='manufacturer'/><entry name='product'/>"));
    assertMissing(server::buildServerXml, domain, "<sysinfo> <entry name='serial'>");
  }

  @Test
  void oneFreeTargetIsInsufficientForTwoExtraDisks() throws IOException {
    StringBuilder occupied = new StringBuilder();
    for (char letter = 'b'; letter <= 'y'; letter++) {
      occupied.append("<disk device='cdrom'><target dev='vd").append(letter).append("'/></disk>");
    }
    Files.writeString(domain, DOMAIN.replace("</devices>", occupied + "</devices>"));
    ExtraDisk logs = new ExtraDisk();
    logs.setName("logs");
    logs.setSize(10);
    logs.setPool("default");
    server.setExtraDisks(List.of(data, logs));
    server.getExtraVolPaths().put("logs", "/images/web-01-logs.qcow2");

    assertThatThrownBy(server::buildServerXml)
        .isExactlyInstanceOf(TemplateException.class)
        .hasMessage(
            "Template '"
                + domain
                + "' leaves no free target device name for all 2 extra disks of server 'web-01'");
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"  "})
  void extraDiskNeedsAProvisionedPath(String path) {
    if (path == null) server.getExtraVolPaths().clear();
    else server.getExtraVolPaths().put("data", path);

    assertThatThrownBy(server::buildServerXml)
        .isExactlyInstanceOf(TemplateException.class)
        .hasMessage(NO_PATH);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void missingMarkerOrTokenBlocksTheDomainAndSeed(boolean tokenless) {
    server.setInit(tokenless ? InitMarker.adopted(Instant.parse("2026-09-25T10:00:00Z")) : null);

    assertThatThrownBy(server::buildServerXml)
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessage(NO_INIT);
    assertThatThrownBy(server::buildSeed)
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessage(NO_INIT);
    assertThatThrownBy(server::buildUserDataYaml)
        .isExactlyInstanceOf(IllegalStateException.class)
        .hasMessage(NO_INIT);
  }

  @Nested
  class DomainErrorOrder {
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

  static Stream<Arguments> networkErrors() {
    return Stream.of(
        Arguments.of("version: 2", "missing 'ethernets'"),
        Arguments.of("ethernets: []", "'ethernets' must be a mapping"),
        Arguments.of("ethernets: {}", "missing 'vif0'"),
        Arguments.of("ethernets: {vif0: false}", "'vif0' must be a mapping"));
  }

  @ParameterizedTest
  @MethodSource("networkErrors")
  void networkConfigRequiresMappings(String yaml, String problem) throws IOException {
    Path network = Files.writeString(dir.resolve("network-config.yml"), yaml);
    templates.setNetworkConfigTmpl(network.toString());

    assertThatThrownBy(server::buildNetworkConfigYaml)
        .isExactlyInstanceOf(TemplateException.class)
        .hasMessage(
            "Malformed network-config template '" + network + "': " + problem + " for 'web-01'");
  }

  @ParameterizedTest
  @ValueSource(strings = {"meta-data", "user-data", "network-config"})
  void seedKeepsTheCauseOfMissingAndMalformedYaml(String part) throws IOException {
    Path broken = dir.resolve(part + ".yml");
    Path valid = Files.writeString(dir.resolve("valid.yml"), "ethernets: {vif0: {}}");
    templates.setMetaDataTmpl((part.equals("meta-data") ? broken : valid).toString());
    templates.setUserDataTmpl((part.equals("user-data") ? broken : valid).toString());
    templates.setNetworkConfigTmpl((part.equals("network-config") ? broken : valid).toString());
    String message = "Failed to build " + part + " YAML for 'web-01'";

    assertThatThrownBy(server::buildSeed)
        .isExactlyInstanceOf(TemplateException.class)
        .hasMessage(message)
        .hasCauseInstanceOf(FileNotFoundException.class);

    Files.writeString(broken, "data: [");
    assertThatThrownBy(server::buildSeed)
        .isExactlyInstanceOf(TemplateException.class)
        .hasMessage(message)
        .hasCauseInstanceOf(JsonProcessingException.class);

    Files.writeString(broken, "---\n");
    assertThatThrownBy(server::buildSeed)
        .isExactlyInstanceOf(TemplateException.class)
        .hasMessage(message)
        .hasCauseInstanceOf(IOException.class);
  }
}
