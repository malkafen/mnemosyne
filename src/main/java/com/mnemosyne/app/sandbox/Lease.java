package com.mnemosyne.app.sandbox;

import com.mnemosyne.app.utils.XmlUtil;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import org.w3c.dom.Element;

/** A lease is valid only on the specific domain that was created for it. */
record Lease(
    String id,
    String owner,
    String session,
    String pool,
    String network,
    String os,
    String cidr,
    int cpu,
    int ram,
    int disk,
    long created,
    long expires,
    String name) {
  static final String MANAGER = "mnemosyne-sandbox";
  static final String NS = XmlUtil.MNEM_NS;
  private static final String IDENTIFIER = "[A-Za-z0-9_][A-Za-z0-9._-]{0,127}";

  Lease {
    uuid(id);
    if (name != null) SandboxProfile.checkName("lease name", name);
    for (String value : List.of(owner, session, pool, network, os))
      if (!value.matches(IDENTIFIER))
        throw new IllegalArgumentException("Invalid sandbox identifier");
    if (!cidr.matches("(?:[0-9]{1,3}\\.){3}[0-9]{1,3}/[0-9]{1,2}")
        || cpu < 1
        || ram < 1
        || disk < 1
        || created <= 0
        || expires <= created) throw new IllegalArgumentException("Invalid sandbox lease");
    Instant.ofEpochSecond(expires);
  }

  static void checkSession(String session) {
    if (!session.matches(IDENTIFIER))
      throw new IllegalArgumentException("Invalid --session identifier");
  }

  static String uuid(String id) {
    if (id == null || !id.matches("sb-[0-9a-f]{32}"))
      throw new IllegalArgumentException("Expected sb- followed by 32 lowercase hex digits");
    return id.substring(3).replaceFirst("(.{8})(.{4})(.{4})(.{4})(.{12})", "$1-$2-$3-$4-$5");
  }

  String uuid() {
    return uuid(id);
  }

  String root() {
    return id + ".qcow2";
  }

  String seed() {
    return id + "-seed.iso";
  }

  String ip() {
    return cidr.split("/")[0];
  }

  boolean expired(Instant now) {
    return expires <= now.getEpochSecond();
  }

  boolean reserved() {
    return session.startsWith("warming-") || session.startsWith("warm-");
  }

  void requireAssigned() {
    if (reserved()) throw new IllegalStateException("Reserved sandbox, use acquire first");
  }

  Lease withSession(String next) {
    return new Lease(
        id, owner, next, pool, network, os, cidr, cpu, ram, disk, created, expires, name);
  }

  Lease extend(Duration extra, Duration maximum) {
    if (extra.getSeconds() < 1 || expires - created > maximum.getSeconds() - extra.getSeconds())
      throw new IllegalArgumentException("--ttl must keep the total lease within limits.maxTtl");
    return withExpiry(expires + extra.getSeconds());
  }

  boolean includes(Lease earlier) {
    return earlier.expires <= expires && earlier.withExpiry(expires).equals(this);
  }

  private Lease withExpiry(long expiry) {
    return new Lease(
        id, owner, session, pool, network, os, cidr, cpu, ram, disk, created, expiry, name);
  }

  String metadata() {
    return "<metadata>" + element(" xmlns=\"" + NS + "\"") + "</metadata>";
  }

  // libvirt adds the namespace to the element and its children in setMetadata.
  String metadataElement() {
    return element("");
  }

  private String element(String namespace) {
    String nameAttribute = name == null ? "" : " name=\"" + name + "\"";
    return """
      <mnemosyne%s>
        <managedBy>%s</managedBy><serverId>%s</serverId>
        <lease version="1" owner="%s" session="%s" pool="%s" network="%s" os="%s" cidr="%s"
          cpu="%s" ram="%s" disk="%s" created="%s" expires="%s"%s/>
      </mnemosyne>
      """
        .formatted(
            namespace,
            MANAGER,
            id,
            owner,
            session,
            pool,
            network,
            os,
            cidr,
            cpu,
            ram,
            disk,
            created,
            expires,
            nameAttribute);
  }

  static List<Element> children(Element e, String ns, String name) {
    List<Element> result = new ArrayList<>();
    for (var child = e.getFirstChild(); child != null; child = child.getNextSibling())
      if (child instanceof Element el
          && Objects.equals(el.getNamespaceURI(), ns)
          && el.getLocalName().equals(name)) result.add(el);
    return result;
  }

  static Element one(Element e, String ns, String name) {
    var list = children(e, ns, name);
    if (list.size() != 1)
      throw new IllegalStateException("Expected exactly one " + name + " in sandbox XML");
    return list.get(0);
  }

  static Element one(Element e, String name) {
    return one(e, null, name);
  }

  static Optional<Lease> parse(Element domain) {
    if (!"domain".equals(domain.getTagName()))
      throw new IllegalStateException("Expected domain XML");
    if (children(domain, null, "metadata").isEmpty()) return Optional.empty();
    var metadata = one(domain, "metadata");
    if (children(metadata, NS, "mnemosyne").isEmpty()) return Optional.empty();
    var m = one(metadata, NS, "mnemosyne");
    if (children(m, NS, "managedBy").isEmpty()
        || !MANAGER.equals(one(m, NS, "managedBy").getTextContent())) return Optional.empty();
    var tag = one(m, NS, "lease");
    String id = one(m, NS, "serverId").getTextContent();
    if (!"1".equals(tag.getAttribute("version"))
        || !one(domain, "name").getTextContent().equals(id)
        || !uuid(id).equals(one(domain, "uuid").getTextContent()))
      throw new IllegalStateException("Sandbox identity mismatch");
    return Optional.of(
        new Lease(
            id,
            tag.getAttribute("owner"),
            tag.getAttribute("session"),
            tag.getAttribute("pool"),
            tag.getAttribute("network"),
            tag.getAttribute("os"),
            tag.getAttribute("cidr"),
            Integer.parseInt(tag.getAttribute("cpu")),
            Integer.parseInt(tag.getAttribute("ram")),
            Integer.parseInt(tag.getAttribute("disk")),
            Long.parseLong(tag.getAttribute("created")),
            Long.parseLong(tag.getAttribute("expires")),
            tag.hasAttribute("name") ? tag.getAttribute("name") : null));
  }
}
