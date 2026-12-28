package com.mnemosyne.app.sandbox;

import com.mnemosyne.app.libvirt.HostConnection;
import com.mnemosyne.app.utils.XmlUtil;
import java.util.Set;
import java.util.TreeSet;
import javax.xml.xpath.XPathFactory;
import org.libvirt.Connect;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

final class HostCpu {
  static Set<String> features(Connect connection, Document capabilities) throws Exception {
    var xpath = XPathFactory.newInstance().newXPath();
    var cpu =
        (Element) xpath.evaluateExpression("/capabilities/host/cpu", capabilities, Node.class);
    if (cpu == null) return Set.of();
    var present = new TreeSet<String>();
    var excluded = new TreeSet<String>();
    collect(cpu, present, excluded);
    if (connection instanceof HostConnection host && !xpath.evaluate("model", cpu).isBlank()) {
      String expanded = host.expandCpu(XmlUtil.serializeFragment(cpu, "host CPU"));
      if (expanded != null) {
        var root = XmlUtil.parse(expanded).getDocumentElement();
        if ("cpu".equals(root.getTagName())) collect(root, present, excluded);
      }
    }
    present.removeAll(excluded);
    return present;
  }

  private static void collect(Element cpu, Set<String> present, Set<String> excluded) {
    for (var child = cpu.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (!(child instanceof Element flag) || !"feature".equals(flag.getTagName())) continue;
      String name = flag.getAttribute("name");
      if (name.isBlank()) continue;
      switch (flag.getAttribute("policy")) {
        case "", "require", "force" -> present.add(name);
        case "disable", "forbid" -> excluded.add(name);
      }
    }
  }
}
