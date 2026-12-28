package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.libvirt.Connect;
import org.libvirt.LibvirtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class HostMemory {
  static final long RESERVE_MIB = 1024;
  private static final Logger log = LoggerFactory.getLogger(HostMemory.class);
  private static final Pattern MEMORY =
      Pattern.compile(
          "MemTotal:[ \\t]+([0-9]{1,16}) kB\\nMemAvailable:[ \\t]+([0-9]{1,16}) kB\\n?");

  static long availableMiB(Connect connection, SandboxProfile profile)
      throws LibvirtException, InterruptedException {
    // libvirt reports free pages. Linux MemAvailable also accounts for reclaimable cache.
    if ("QEMU".equals(connection.getType())) {
      try {
        var available = probe(command(profile), 5_000);
        if (available.isPresent()) return available.getAsLong();
        log.debug("No valid MemAvailable measurement, using libvirt free memory");
      } catch (IOException e) {
        log.debug("Host memory probe unavailable, using libvirt free memory", e);
      }
    }
    return connection.getFreeMemory() >> 20;
  }

  static List<String> command(SandboxProfile profile) {
    return List.of(
        "ssh",
        "-nTa",
        "-F",
        "/dev/null",
        "-oBatchMode=yes",
        "-oIdentitiesOnly=yes",
        "-oStrictHostKeyChecking=yes",
        "-oConnectTimeout=4",
        "-i",
        profile.key(),
        "-p",
        String.valueOf(profile.port()),
        profile.user() + "@" + profile.host(),
        "grep -E '^(MemTotal|MemAvailable):' /proc/meminfo");
  }

  static OptionalLong probe(List<String> command, long timeoutMillis)
      throws IOException, InterruptedException {
    var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
    try (var transport = new GuestTransport()) {
      var process = transport.start(builder);
      process.getOutputStream().close();
      if (!process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS) || process.exitValue() != 0)
        return OptionalLong.empty();
      try (var output = process.getInputStream()) {
        byte[] bytes = output.readNBytes(129);
        if (bytes.length > 128) return OptionalLong.empty();
        return parse(new String(bytes, StandardCharsets.US_ASCII));
      }
    }
  }

  static OptionalLong parse(String output) {
    var match = MEMORY.matcher(output);
    if (!match.matches()) return OptionalLong.empty();
    long total = Long.parseLong(match.group(1));
    long available = Long.parseLong(match.group(2));
    if (total == 0 || available > total) return OptionalLong.empty();
    return OptionalLong.of(available >> 10);
  }
}
