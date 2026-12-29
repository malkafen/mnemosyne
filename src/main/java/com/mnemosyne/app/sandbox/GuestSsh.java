package com.mnemosyne.app.sandbox;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

final class GuestSsh {
  private GuestSsh() {}

  static void validateSocket(String socket, String id) {
    if (socket != null
        && (!socket.matches("/[A-Za-z0-9_./-]+")
            || !socket.endsWith("/" + id + "/ssh.sock")
            || !socket.equals(Path.of(socket).normalize().toString())))
      throw new IllegalArgumentException("Invalid guest SSH socket");
  }

  static void validateHost(String host, int port, String user) {
    if (!host.matches("[a-zA-Z0-9][a-zA-Z0-9._-]*")
        || !user.matches("[a-zA-Z0-9_][a-zA-Z0-9_.-]*")
        || port < 1
        || port > 65535) {
      throw new IllegalArgumentException("Invalid SSH host, user or port");
    }
  }

  static void validateIdentity(String id, String ip) {
    if (!id.matches("sb-[0-9a-f]{32}")) throw new IllegalArgumentException("Invalid sandbox ID");
    if (!ip.matches("[0-9]{1,3}(\\.[0-9]{1,3}){3}")
        || Arrays.stream(ip.split("\\."))
            .anyMatch(o -> Integer.parseInt(o) > 255 || (o.startsWith("0") && o.length() > 1))) {
      throw new IllegalArgumentException("Invalid guest IPv4 address");
    }
  }

  static void validatePaths(String proxyPath, String guestKey, Path stateDir) {
    // OpenSSH expands tokens in configuration options and invokes ProxyCommand via a shell.
    for (String path : List.of(proxyPath, guestKey, stateDir.toString())) {
      if (!path.matches("/[a-zA-Z0-9_./+-]+"))
        throw new IllegalArgumentException("Use an absolute SSH path with simple characters");
    }
  }

  private static int connectTimeout(Guest guest) {
    return guest.socket() == null ? 5 : 20;
  }

  private static String proxy(Guest guest) {
    String relay = "/usr/bin/nc -U " + guest.socket();
    if (guest.host() == null) return relay;
    String login = guest.user() + "@" + guest.host();
    return "ssh -F /dev/null -o BatchMode=yes -o IdentitiesOnly=yes -o StrictHostKeyChecking=yes"
        + " -o ConnectTimeout="
        + connectTimeout(guest)
        + " -o LogLevel=ERROR -i "
        + guest.key()
        + " -p "
        + guest.port()
        + (guest.socket() == null
            ? " -W " + guest.ip() + ":22 " + login
            : " " + login + " " + relay);
  }

  static List<String> options(Guest guest, Path file) {
    return List.of(
        "-F",
        "/dev/null",
        "-i",
        guest.guestKey(),
        "-oBatchMode=yes",
        "-oIdentitiesOnly=yes",
        "-oConnectTimeout=" + connectTimeout(guest),
        "-oLogLevel=ERROR",
        "-oGlobalKnownHostsFile=/dev/null",
        "-oUserKnownHostsFile=" + file,
        "-oHostKeyAlias=" + guest.id(),
        "-oStrictHostKeyChecking=" + (file.equals(guest.pin()) ? "yes" : "accept-new"),
        "-oProxyCommand=" + proxy(guest));
  }
}
