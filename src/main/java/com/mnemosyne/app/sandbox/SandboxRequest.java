package com.mnemosyne.app.sandbox;

import java.util.HashSet;
import java.util.List;

record SandboxRequest(
    String os, SandboxProfile.Specs specs, int count, String name, List<String> labels) {
  SandboxRequest(String os, SandboxProfile.Specs specs, int count, String name) {
    this(os, specs, count, name, List.of());
  }

  SandboxRequest {
    labels = List.copyOf(labels);
    if (name != null) {
      if (!labels.isEmpty())
        throw new IllegalArgumentException("Pass only one of --name and --names");
      if (count != 1) throw new IllegalArgumentException("--name requires --count 1");
      SandboxProfile.checkName("--name", name);
    }
    if (!labels.isEmpty() && count != labels.size())
      throw new IllegalArgumentException("--count must match the number of labels");
    for (String label : labels) SandboxProfile.checkName("--names", label);
    if (new HashSet<>(labels).size() != labels.size())
      throw new IllegalArgumentException("Use distinct labels in --names");
  }

  String label(int index) {
    return labels.isEmpty() ? name : labels.get(index);
  }
}
