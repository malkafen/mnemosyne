package com.mnemosyne.app.sandbox;

import com.mnemosyne.app.sandbox.SandboxDoctor.Check;
import java.util.*;

final class GuestDiagnostics {
  private static final String SCRIPT =
      """
      if state=$(cloud-init status 2>/dev/null) && [ "$state" = "status: done" ]; then
        echo ready
      else
        echo pending
      fi
      if grep -Eq '^[[:space:]]*nameserver[[:space:]]+[^[:space:]#]+' /etc/resolv.conf; then
        echo dns
      else
        echo missing
      fi
      if [ -z "$1" ]; then
        echo skipped
      elif getent ahostsv4 "$1" >/dev/null 2>&1; then
        echo resolved
      else
        echo failed
      fi
      if [ -c /dev/kvm ] && [ -r /dev/kvm ] && [ -w /dev/kvm ]; then
        echo kvm
      else
        echo unavailable
      fi
      echo "cpu $(awk -F: '/^flags[[:space:]]*:/ {print $2; exit}' /proc/cpuinfo)"
      """;

  static List<String> command(String dnsName) {
    return List.of("sh", "-c", SCRIPT, "doctor", Objects.toString(dnsName, ""));
  }

  static Map<String, Check> parse(String output, boolean resolve) {
    var lines = output.lines().toList();
    validateResponse(lines, resolve);
    var flags = new TreeSet<>(Arrays.asList(lines.get(4).substring(4).trim().split("[ \t]+")));
    flags.remove("");
    boolean nested = lines.get(3).equals("kvm") && (flags.contains("vmx") || flags.contains("svm"));
    return Map.of(
        "guest.cloudInit",
            lines.get(0).equals("ready")
                ? new Check("ok", "cloud-init completed")
                : new Check("failed", "Check cloud-init status and logs"),
        "guest.dns",
            lines.get(1).equals("dns")
                ? new Check("ok", "Resolver configured")
                : new Check("warning", "Check dns and /etc/resolv.conf"),
        "guest.resolve", resolution(lines.get(2)),
        "guest.cpu",
            flags.isEmpty()
                ? new Check("skipped", "No CPU flags in /proc/cpuinfo")
                : new Check("ok", String.join(" ", flags)),
        "guest.nested",
            nested
                ? new Check("ok", "Virtualization flag and access to /dev/kvm present")
                : new Check(
                    "warning", "Check nested KVM, vmx or svm exposure and /dev/kvm permissions"));
  }

  private static void validateResponse(List<String> lines, boolean resolve) {
    if (lines.size() != 5
        || !lines.get(0).matches("ready|pending")
        || !lines.get(1).matches("dns|missing")
        || !lines.get(2).matches(resolve ? "resolved|failed" : "skipped")
        || !lines.get(3).matches("kvm|unavailable")
        || !lines.get(4).matches("cpu [a-zA-Z0-9_.\t -]*"))
      throw new IllegalArgumentException("Invalid guest diagnostic response");
  }

  private static Check resolution(String value) {
    return switch (value) {
      case "resolved" -> new Check("ok", "IPv4 name resolution succeeded");
      case "failed" -> new Check("failed", "Check --dns-name, getent and guest resolvers");
      default -> new Check("skipped", "Pass --dns-name to test name resolution");
    };
  }
}
