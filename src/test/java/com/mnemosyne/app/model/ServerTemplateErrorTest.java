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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.xml.sax.SAXParseException;

class ServerTemplateErrorTest extends ServerTemplateFixture {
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
