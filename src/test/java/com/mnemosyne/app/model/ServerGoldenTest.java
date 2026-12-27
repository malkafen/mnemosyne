package com.mnemosyne.app.model;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.mnemosyne.app.utils.XmlUtil;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.Element;

class ServerGoldenTest {
  private static final Path RESOURCES = Path.of("src/test/resources");
  private static final Path GOLDEN = RESOURCES.resolve("golden/server");
  private static final String TOKEN = "0123456789abcdef0123456789abcdef";
  private static final InitMarker PENDING =
      new InitMarker("pending", TOKEN, "2026-09-25T10:00:00Z", null);
  private static final InitMarker FINISHED = PENDING.finish(Instant.parse("2026-09-25T10:02:03Z"));
  private static final String ROOT = "/images/web-01.qcow2";
  private static final String LOGS = "/images/web-01-logs.qcow2";
  private static final String DATA = "/images/web-01-data.qcow2";
  private static final String CACHE = "/images/web-01-cache.qcow2";

  private static void assertGolden(String file, String actual) throws IOException {
    assertThat(actual).as(file).isEqualTo(Files.readString(GOLDEN.resolve(file), UTF_8));
  }

  private static Server server() {
    Templates templates = new Templates();
    templates.setServerTmpl(GOLDEN.resolve("domain-template.xml").toString());
    templates.setVolTmpl(RESOURCES.resolve("volume.xml").toString());
    templates.setMetaDataTmpl(RESOURCES.resolve("meta-data.yml").toString());
    templates.setUserDataTmpl(GOLDEN.resolve("user-template.yml").toString());
    templates.setNetworkConfigTmpl(GOLDEN.resolve("network-template.yml").toString());

    Server server = new Server();
    server.setTemplates(templates);
    server.setId("node-17");
    server.setName("web-01");
    server.setCpu(4);
    server.setRam(3072);
    server.setDisk(35);
    server.setVolPath(ROOT);
    server.setNetwork("guest-network");
    server.setIp("192.0.2.10/24");
    server.setMetaUrl("https://example.com/seed");
    server.setInit(PENDING);
    return server;
  }

  private static ExtraDisk disk(String name, int size) {
    ExtraDisk disk = new ExtraDisk();
    disk.setName(name);
    disk.setSize(size);
    disk.setPool("default");
    return disk;
  }

  private static Server withExtraDisks() {
    Server server = server();
    server.setExtraDisks(List.of(disk("logs", 20), disk("data", 80), disk("cache", 15)));
    server.getExtraVolPaths().put("logs", LOGS);
    server.getExtraVolPaths().put("data", DATA);
    server.getExtraVolPaths().put("cache", CACHE);
    server.getReusedVolPaths().add(DATA);
    return server;
  }

  @Test
  void minimalDomainUsesIdAsNameAndOmitsAbsentCreationTime() throws IOException {
    Server server = server();
    server.getTemplates().setServerTmpl(RESOURCES.resolve("server-template.xml").toString());
    server.setName(null);
    server.setVolPath("/images/node-17.qcow2");
    server.setInit(new InitMarker("pending", TOKEN, null, null));

    assertGolden("domain-minimal.xml", server.buildServerXml());
  }

  @ParameterizedTest
  @ValueSource(strings = {"https://example.com/seed", "https://example.com/seed/"})
  void domainWithReusedRootAndDataDisks(String metaUrl) throws IOException {
    Server server = withExtraDisks();
    server.setMetaUrl(metaUrl);
    server.getReusedVolPaths().add(ROOT);

    assertGolden("domain-disks.xml", server.buildServerXml());
  }

  @Test
  void rootAndExtraVolumes() throws IOException {
    Server server = server();
    assertGolden("volume-root.xml", server.buildVolumeXml());
    assertGolden("volume-extra.xml", server.buildExtraVolumeXml(disk("data", 80)));
  }

  @Test
  void standaloneDiskForAttachment() throws IOException {
    assertGolden("disk-extra.xml", server().buildExtraDiskXml(disk("data", 80), "sdg", DATA));
  }

  @Test
  void metadataWithoutVolumesOrInit() throws IOException {
    assertGolden(
        "metadata-empty.xml", server().buildMnemosyneMetadataXml(List.of(), List.of(), null));
  }

  @Test
  void metadataWithOwnedVolumesOnly() throws IOException {
    assertGolden(
        "metadata-owned.xml",
        server().buildMnemosyneMetadataXml(List.of(ROOT, LOGS), List.of(), PENDING));
  }

  @Test
  void metadataWithReusedVolumesOnly() throws IOException {
    assertGolden(
        "metadata-reused.xml",
        server().buildMnemosyneMetadataXml(List.of(), List.of(ROOT, DATA), FINISHED));
  }

  @Test
  void metadataAfterPhoneHome() throws IOException {
    assertGolden(
        "metadata-mixed.xml",
        server().buildMnemosyneMetadataXml(List.of(LOGS, CACHE), List.of(ROOT, DATA), FINISHED));
  }

  @Test
  void metadataRoundTripsPathsWithoutNormalizingOrDecodingThem() throws Exception {
    String owned = "/images/a&b/<web's>\troot.qcow2";
    String reused = "/images/&amp;/\"data\"\r\n.qcow2";
    String xml = server().buildMnemosyneMetadataXml(List.of(owned), List.of(reused), null);

    Document metadata = XmlUtil.parse(xml);
    Element disk = (Element) metadata.getElementsByTagName("disk").item(0);
    Element volume = (Element) metadata.getElementsByTagName("volume").item(0);
    assertThat(disk.getAttribute("path")).isEqualTo(owned);
    assertThat(volume.getAttribute("path")).isEqualTo(reused);
  }

  @ParameterizedTest
  @ValueSource(strings = {"https://example.com/seed", "https://example.com/seed/"})
  void seedWithGateway(String metaUrl) throws IOException {
    Server server = server();
    server.setMetaUrl(metaUrl);
    server.setGateway("192.0.2.254");

    Server.Seed seed = server.buildSeed();

    assertThat(seed.name()).isEqualTo("web-01");
    assertThat(seed.token()).isEqualTo(TOKEN);
    assertGolden("meta-data.yml", seed.metaData());
    assertGolden("user-data.yml", seed.userData());
    assertGolden("network-gateway.yml", seed.networkConfig());
  }

  @Test
  void seedWithoutGateway() throws IOException {
    assertGolden("network-no-gateway.yml", server().buildSeed().networkConfig());
  }

  @ParameterizedTest
  @CsvSource({
    "4, 3072, 4a64ef052107ec4402c73bb17314f9b383bc1e3178a0047f8a666f39343ddd53",
    "1, 23, 98ec23a1433a85ce8dae8334e3814820217d5494e3385742aa03f88ccc877bf4",
    "12, 3, 7f89e06e2dc4088b0dd628e968ecf482b05ef130607594b565d6574f7313f73c"
  })
  void specHashMatchesTheInstance(int cpu, long ram, String expected) {
    Server server = new Server();
    server.setCpu(cpu);
    server.setRam(ram);

    assertThat(Server.specHash(cpu, ram)).isEqualTo(expected);
    assertThat(server.getSpecHash()).isEqualTo(Server.specHash(cpu, ram));
  }

  @Test
  void specHashSeparatesCpuFromRam() {
    assertThat(Server.specHash(1, 23)).isNotEqualTo(Server.specHash(12, 3));
  }

  @Test
  void ownedPathsStartWithRootThenFollowProvisioningOrderSkippingReusedVolumes() {
    Server server = withExtraDisks();
    assertThat(server.ownedPaths()).containsExactly(ROOT, LOGS, CACHE);

    server.setVolPath(null);
    assertThat(server.ownedPaths()).containsExactly(LOGS, CACHE);
  }
}
