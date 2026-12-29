package com.mnemosyne.app.sandbox;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.w3c.dom.Element;

final class SandboxXml {
  private SandboxXml() {}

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
}
