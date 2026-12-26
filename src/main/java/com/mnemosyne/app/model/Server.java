package com.mnemosyne.app.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.mnemosyne.app.exception.TemplateException;
import com.mnemosyne.app.utils.Sha256Util;
import com.mnemosyne.app.utils.XmlUtil;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import lombok.Getter;
import lombok.Setter;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

@Setter
@Getter
public class Server {

  private static final String IPV4_PATTERN =
      "^((25[0-5]|2[0-4]\\d|[01]?\\d\\d?)\\.){3}(25[0-5]|2[0-4]\\d|[01]?\\d\\d?)$";
  private static final String IPV4_CIDR_PATTERN =
      "^((25[0-5]|2[0-4]\\d|[01]?\\d\\d?)\\.){3}(25[0-5]|2[0-4]\\d|[01]?\\d\\d?)/(3[0-2]|[12]?\\d)$";

  /**
   * An RFC 1123 host name: dot-separated labels of 1-63 letters, digits and hyphens, none starting
   * or ending with a hyphen, 253 characters at most. The name is the domain, the host name, the
   * volume file and part of the seed URL at once, and this is what all four accept.
   */
  static final String HOSTNAME_PATTERN =
      "^(?=.{1,253}$)[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
          + "(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$";

  static final String HOSTNAME_MESSAGE =
      "must be a host name: letters, digits, '-' and '.', labels of at most 63 characters"
          + " not starting or ending with '-' (e.g. web-01 or web-01.example.lan)";

  @Pattern(regexp = HOSTNAME_PATTERN, message = "Server name " + HOSTNAME_MESSAGE)
  private String name;

  // The id is the name whenever `name` is left out, so it is held to the same rule.
  @NotBlank(message = "Server id is required")
  @Pattern(regexp = HOSTNAME_PATTERN, message = "Server id " + HOSTNAME_MESSAGE)
  private String id;

  private String specHash;

  @Min(value = 1, message = "CPU must be at least 1")
  @Max(value = 128, message = "CPU must not exceed 128")
  private int cpu;

  @Min(value = 256, message = "RAM must be at least 256 MiB")
  @Max(value = 1048576, message = "RAM must not exceed 1048576 MiB (1 TiB)")
  private long ram;

  @NotBlank(message = "IP address is required")
  @Pattern(
      regexp = IPV4_CIDR_PATTERN,
      message = "IP must be in CIDR notation (e.g. 192.168.70.70/24)")
  private String ip;

  @Pattern(
      regexp = IPV4_PATTERN,
      message = "Gateway must be a valid IPv4 address (e.g. 192.168.70.1)")
  private String gateway;

  @Positive(message = "Disk size must be greater than 0")
  @Min(value = 10, message = "Disk size must be at least 10 GiB")
  private int disk = 30;

  @NotBlank(message = "Storage pool name is required")
  private String pool = "default";

  /**
   * Additional blank disks, attached after the root one in the order listed here. Optional: a
   * server without the key gets exactly the disk it has always had.
   *
   * <p>The cap is far below the 25 target names a {@code vd} bus offers, on purpose: it leaves room
   * for a disk or a cdrom somebody attached by hand without Mnemosyne running out of letters.
   */
  @Valid
  @Size(max = 24, message = "At most 24 extra disks per server")
  private List<ExtraDisk> extraDisks = List.of();

  /**
   * Paths of the provisioned extra volumes, keyed by disk name. Filled in by the reconciler once
   * the volumes exist, the way {@link #volPath} is for the root disk: the domain XML cannot be
   * built before the disks it points at have a path on the host.
   */
  private Map<String, String> extraVolPaths = new LinkedHashMap<>();

  private Templates templates;

  private String volLookup;

  @NotBlank(message = "Cloud-init metadata base URL is required")
  @Pattern(regexp = "^https?://.+", message = "metaUrl must be a valid HTTP/HTTPS URL")
  private String metaUrl;

  private String volPath = null;

  /**
   * Paths among {@link #volPath} and {@link #extraVolPaths} that were already in the pool when the
   * reconciler asked for them. Recorded in {@code <mnem:reused-disks>} instead of {@code
   * <mnem:disks>}, so they are never deleted with the VM.
   */
  private Set<String> reusedVolPaths = new LinkedHashSet<>();

  /**
   * The {@code <mnem:init>} this VM is created with, set by the reconciler before anything is built
   * from it. Its token goes into the seed URL, which is how the guest's phone_home proves it is
   * this guest.
   */
  private InitMarker init;

  @NotBlank(message = "Libvirt network name is required")
  private String network = "default";

  /** Whether the VM should be running; reconciled on every run, not only at creation. */
  private boolean launch = true;

  /** Libvirt autostart; {@code null} leaves whatever the domain already has. */
  private Boolean autostart;

  /** An {@code extraDisks:} key present but empty deserializes to null; an absent list is fine. */
  public void setExtraDisks(List<ExtraDisk> extraDisks) {
    this.extraDisks = extraDisks == null ? List.of() : extraDisks;
  }

  /**
   * Two disks with one name would fight over the same volume file and the same {@code <serial>},
   * and the second would silently win. Bean Validation cannot express it per field, so it is
   * asserted across the list.
   */
  @AssertTrue(message = "extraDisks names must be unique within a server")
  public boolean isExtraDiskNamesUnique() {
    List<String> names =
        extraDisks.stream().map(ExtraDisk::getName).filter(Objects::nonNull).toList();
    return names.size() == Set.copyOf(names).size();
  }

  /** Volume names the extra disks of this server occupy in their pools. */
  public List<String> extraVolNames() {
    return extraDisks.stream().map(d -> d.volName(getName())).toList();
  }

  /**
   * What the cloud-init server hands out for one VM. {@code token} is the path segment every
   * request for it has to carry; it is never logged.
   */
  public record Seed(
      String name, String token, String metaData, String userData, String networkConfig) {}

  public Seed buildSeed() {
    return new Seed(
        getName(),
        requireInit().token(),
        buildMetaData(),
        buildUserDataYaml(),
        buildNetworkConfigYaml());
  }

  /**
   * {@code <metaUrl>/<name>/<token>/}. The token keeps both the seed and phone_home to the guest
   * the domain was built for: the SMBIOS serial that carries this URL is readable by root inside
   * the guest and by whoever can already manage the domain on the host, and by nobody else.
   */
  private String seedUrl() {
    String base = metaUrl.endsWith("/") ? metaUrl : metaUrl + "/";
    return base + getName() + "/" + requireInit().token() + "/";
  }

  private InitMarker requireInit() {
    if (init == null || init.token() == null)
      throw new IllegalStateException("No init marker with a token for server '" + getName() + "'");
    return init;
  }

  public static String specHash(int cpu, long ram) {
    String spec = String.join("\u001f", String.valueOf(cpu), String.valueOf(ram));
    return Sha256Util.sha256Hex(spec);
  }

  public String getName() {
    return (name == null || name.isBlank()) ? id : name;
  }

  /**
   * The disk image is named after the VM plus the extension of the format the volume template
   * creates, so a file-backed pool holds `<vm>.qcow2` next to the base images it was cloned from.
   */
  public String getVolName() {
    return getName() + ".qcow2";
  }

  public String getSpecHash() {
    return specHash(this.cpu, this.ram);
  }

  // XML builders

  public String buildVolumeXml() {
    String tmpl = this.templates.getVolTmpl();
    ServerXmlTemplate xml = new ServerXmlTemplate(this);
    Document doc = ServerXmlTemplate.loadXmlTemplate(tmpl);
    xml.setElementText(doc, tmpl, "name", getVolName());
    xml.setElementText(doc, tmpl, "capacity", String.valueOf(this.disk));
    return xml.documentToString(doc);
  }

  /**
   * Volume XML for one extra disk, from the same template as the root disk.
   *
   * <p>The template needs nothing added for this: it already describes a sparse qcow2 of a given
   * capacity. The difference is in how the volume is created, not in what it looks like — an extra
   * disk is created empty instead of being cloned from the base image and resized.
   */
  public String buildExtraVolumeXml(ExtraDisk disk) {
    String tmpl = this.templates.getVolTmpl();
    ServerXmlTemplate xml = new ServerXmlTemplate(this);
    Document doc = ServerXmlTemplate.loadXmlTemplate(tmpl);
    xml.setElementText(doc, tmpl, "name", disk.volName(getName()));
    xml.setElementText(doc, tmpl, "capacity", String.valueOf(disk.getSize()));
    return xml.documentToString(doc);
  }

  /**
   * The {@code <disk>} element for one extra disk, on its own, ready for libvirt's {@code
   * attachDeviceFlags}. Used when the disk is added to a domain that already exists; at creation
   * the same element goes straight into the domain XML.
   */
  public String buildExtraDiskXml(ExtraDisk disk, String targetDev, String path) {
    return new ServerDiskXml(this).buildExtraDiskXml(disk, targetDev, path);
  }

  public String buildServerXml() {
    String tmpl = this.templates.getServerTmpl();
    Document doc = ServerXmlTemplate.loadXmlTemplate(tmpl);
    new ServerXmlTemplate(this).setElementText(doc, tmpl, "name", getName());
    XmlUtil.setMemory(doc, "memory", this.ram);
    new ServerXmlTemplate(this).setElementText(doc, tmpl, "vcpu", String.valueOf(this.cpu));
    new ServerXmlTemplate(this)
        .setElementTextNS(doc, "https://mnemosyne.dev/schema/v1", "serverId", getId());
    appendMetadata(doc);
    setCloudInitSerial(doc);
    setDiskSource(doc);
    new ServerDiskXml(this).appendExtraDisks(doc);
    setInterfaceNetwork(doc);
    return new ServerXmlTemplate(this).documentToString(doc);
  }

  /**
   * The whole {@code <mnem:mnemosyne>} element, for {@code setMetadata}, which replaces it rather
   * than merging. {@code ownedPaths} are the volumes Mnemosyne created, {@code reusedPaths} the
   * ones it found in the pool and attached: none of either for an adopted VM.
   */
  public String buildMnemosyneMetadataXml(
      List<String> ownedPaths, List<String> reusedPaths, InitMarker init) {
    StringBuilder disks = new StringBuilder();
    for (String p : ownedPaths) disks.append(String.format("<disk path='%s'/>", p));
    StringBuilder reused = new StringBuilder();
    for (String p : reusedPaths) reused.append(String.format("<volume path='%s'/>", p));
    return String.format(
        "<mnemosyne>"
            + "<managedBy>mnemosyne</managedBy>"
            + "<serverId>%s</serverId>"
            + "<specVersion>1</specVersion>"
            + "<disks>%s</disks>"
            + "<reused-disks>%s</reused-disks>"
            + "%s"
            + "</mnemosyne>",
        getId(), disks, reused, init == null ? "" : init.toXml());
  }

  /**
   * Records the volumes this VM is created with next to {@code serverId}: the ones Mnemosyne
   * created in {@code <mnem:disks>}, the ones it found in the pool in {@code <mnem:reused-disks>} —
   * and its {@code <mnem:init>}, pending, so the domain never exists without one. Built here rather
   * than taken from the template, so a customised template needs no new element.
   *
   * <p>A reused volume is a {@code <mnem:volume>}, not a {@code <mnem:disk>}, on purpose: a build
   * from before this record looks up every {@code <mnem:disk>} in the metadata, and would take a
   * reused volume for one of its own and delete it.
   */
  private void appendMetadata(Document doc) {
    String ns = "https://mnemosyne.dev/schema/v1";
    Node meta = doc.getElementsByTagNameNS(ns, "serverId").item(0).getParentNode();
    meta.appendChild(pathList(doc, ns, "mnem:disks", "mnem:disk", ownedPaths()));
    meta.appendChild(
        pathList(doc, ns, "mnem:reused-disks", "mnem:volume", List.copyOf(reusedVolPaths)));
    meta.appendChild(initElement(doc, ns));
  }

  /** {@code <mnem:init state='pending' ...>}, in the XML the domain is defined with. */
  private Element initElement(Document doc, String ns) {
    InitMarker marker = requireInit();
    Element element = doc.createElementNS(ns, "mnem:init");
    element.setAttribute("state", marker.state());
    element.setAttribute("token", marker.token());
    if (marker.created() != null) element.setAttribute("created", marker.created());
    return element;
  }

  private static Element pathList(
      Document doc, String ns, String listTag, String itemTag, List<String> paths) {
    Element list = doc.createElementNS(ns, listTag);
    for (String path : paths) {
      Element item = doc.createElementNS(ns, itemTag);
      item.setAttribute("path", path);
      list.appendChild(item);
    }
    return list;
  }

  /** The volumes this VM was created with that Mnemosyne made itself. */
  public List<String> ownedPaths() {
    List<String> paths = new java.util.ArrayList<>();
    if (this.volPath != null) paths.add(this.volPath);
    paths.addAll(this.extraVolPaths.values());
    paths.removeAll(this.reusedVolPaths);
    return paths;
  }

  private void setCloudInitSerial(Document doc) {
    NodeList entries = doc.getElementsByTagName("entry");
    for (int i = 0; i < entries.getLength(); i++) {
      Element entry = (Element) entries.item(i);
      if ("serial".equals(entry.getAttribute("name"))) {
        entry.setTextContent("ds=nocloud;s=" + seedUrl());
        return;
      }
    }
    throw new TemplateException(
        new ServerXmlTemplate(this)
            .missing(this.templates.getServerTmpl(), "<sysinfo> <entry name='serial'>"));
  }

  private void setInterfaceNetwork(Document doc) {
    Element iface = (Element) doc.getElementsByTagName("interface").item(0);
    if (iface == null) {
      throw new TemplateException(
          new ServerXmlTemplate(this).missing(this.templates.getServerTmpl(), "<interface>"));
    }
    Element source = (Element) iface.getElementsByTagName("source").item(0);
    if (source == null) {
      throw new TemplateException(
          new ServerXmlTemplate(this)
              .missing(this.templates.getServerTmpl(), "<source> inside <interface>"));
    }
    source.setAttribute("network", this.network);
  }

  // YAML builders

  private String buildMetaData() {
    try {
      Map<String, Object> yaml = loadYamlTemplate(this.templates.getMetaDataTmpl());
      yaml.put("instance-id", getId());
      yaml.put("local-hostname", getName());
      return yamlMapper().writeValueAsString(yaml);
    } catch (IOException e) {
      throw new TemplateException("Failed to build meta-data YAML for '" + getName() + "'", e);
    }
  }

  public String buildUserDataYaml() {
    Map<String, Object> phoneHome = new LinkedHashMap<>();
    phoneHome.put("url", seedUrl() + "phone-home");
    phoneHome.put("post", List.of("instance_id", "hostname", "fqdn"));
    phoneHome.put("tries", 10);

    try {
      Map<String, Object> yaml = loadYamlTemplate(this.templates.getUserDataTmpl());
      yaml.put("hostname", getName());
      yaml.put("fqdn", getName());
      yaml.put("phone_home", phoneHome);

      /* Map<String, Object> network = (Map<String, Object>) yaml.get("network");
      Map<String, Object> ethernets = (Map<String, Object>) network.get("ethernets");
      Map<String, Object> enp1s0 = (Map<String, Object>) ethernets.get("enp1s0");
      enp1s0.put("addresses", List.of(this.ip));
      enp1s0.put("gateway4", this.gateway); */
      return "#cloud-config\n" + yamlMapper().writeValueAsString(yaml);
    } catch (IOException e) {
      throw new TemplateException("Failed to build user-data YAML for '" + getName() + "'", e);
    }
  }

  public String buildNetworkConfigYaml() {
    String tmpl = this.templates.getNetworkConfigTmpl();
    try {
      Map<String, Object> yaml = loadYamlTemplate(tmpl);
      Map<String, Object> ethernets = requireMap(yaml, "ethernets", tmpl);
      Map<String, Object> vif0 = requireMap(ethernets, "vif0", tmpl);
      vif0.put("addresses", List.of(this.ip));
      if (this.gateway == null) vif0.remove("gateway4");
      else vif0.put("gateway4", this.gateway);
      return yamlMapper().writeValueAsString(yaml);
    } catch (IOException e) {
      throw new TemplateException("Failed to build network-config YAML for '" + getName() + "'", e);
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> requireMap(Map<String, Object> parent, String key, String tmpl) {
    Object value = parent.get(key);
    if (value == null) {
      throw new TemplateException(
          "Malformed network-config template '"
              + tmpl
              + "': missing '"
              + key
              + "' for '"
              + getName()
              + "'");
    }
    if (!(value instanceof Map)) {
      throw new TemplateException(
          "Malformed network-config template '"
              + tmpl
              + "': '"
              + key
              + "' must be a mapping for '"
              + getName()
              + "'");
    }
    return (Map<String, Object>) value;
  }

  // YAML helpers

  private static ObjectMapper yamlMapper() {
    return new ObjectMapper(new YAMLFactory());
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> loadYamlTemplate(String path) throws IOException {
    return yamlMapper().readValue(new File(path), Map.class);
  }

  private void setDiskSource(Document doc) {
    new ServerDiskXml(this).setDiskSource(doc);
  }
}
