package com.mnemosyne.app.sandbox;

import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.mnemosyne.app.model.CpuMode;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.LongStream;

/** Operator-defined connection, image allowlist, address pool and per-sandbox resource policy. */
public record SandboxProfile(
    String host,
    int port,
    String user,
    String key,
    String pool,
    String network,
    String gateway,
    List<String> dns,
    String ipRange,
    String guestKey,
    String owner,
    CpuMode cpuMode,
    Map<String, String> images,
    Specs defaults,
    Limits limits,
    Mac macos) {

  /** A private QEMU image and lease directory on a local or remote Mac. */
  public record Mac(String directory, String architecture, String acceleration, String qemuPrefix) {
    public Mac {
      checkPath("macos.directory", directory);
      require(directory.length() <= 58, "Use a shorter macos.directory for Unix sockets");
      require(
          architecture.matches("aarch64|x86_64"), "macos.architecture must be aarch64 or x86_64");
      require(acceleration.matches("auto|hvf|tcg"), "macos.acceleration must be auto, hvf or tcg");
      if (qemuPrefix != null) checkPath("macos.qemuPrefix", qemuPrefix);
    }
  }

  private static class MacFields {
    public String directory, qemuPrefix;
    public String architecture = "aarch64", acceleration = "auto";
  }

  public record Specs(int cpu, int ram, int disk, Duration ttl, CpuMode cpuMode) {
    public Specs(int cpu, int ram, int disk, Duration ttl) {
      this(cpu, ram, disk, ttl, CpuMode.HOST_MODEL);
    }
  }

  public record Limits(int maxVMs, int maxCpu, int maxRam, int maxDisk, Duration maxTtl) {}

  private static final String NAME = "[A-Za-z0-9][A-Za-z0-9_.-]{0,126}";
  private static final String LABEL = "[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?";
  private static final String KEY_PATH = "/[A-Za-z0-9_./-]+";

  private static class Fields {
    public String host, user, key, pool, network, gateway, ipRange, guestKey, owner;
    public String cpuMode;
    public MacFields macos;
    public List<String> dns = List.of();
    public Map<String, String> images;
    public int port = 22;
    public Defaults defaults = new Defaults();
    public Bounds limits = new Bounds();
  }

  private static class Defaults {
    public int cpu = 1, ram = 1024, disk = 10;
    public String ttl = "30m";
  }

  private static class Bounds {
    public int maxVMs = 2, maxCpu = 4, maxRam = 4096, maxDisk = 40;
    public String maxTtl = "2h";
  }

  /** Reads one strict YAML document without opening keys or contacting the hypervisor. */
  public static SandboxProfile load(Path file) throws IOException {
    Fields fields = readYaml(file, Fields.class, "profile");
    Defaults d = fields.defaults;
    Bounds b = fields.limits;
    var mac = fields.macos;
    if (mac != null) {
      require(
          fields.pool == null
              && fields.network == null
              && fields.ipRange == null
              && fields.gateway == null
              && fields.dns.isEmpty()
              && fields.cpuMode == null,
          "Omit pool, network, ipRange, gateway, dns and cpuMode for macos");
      fields.pool = "macos";
      fields.network = "user";
    }
    var mode = fields.cpuMode == null ? CpuMode.HOST_MODEL : CpuMode.parse(fields.cpuMode);
    Specs defaults = new Specs(d.cpu, d.ram, d.disk, parseDuration("defaults.ttl", d.ttl), mode);
    Limits limits =
        new Limits(
            b.maxVMs, b.maxCpu, b.maxRam, b.maxDisk, parseDuration("limits.maxTtl", b.maxTtl));
    return new SandboxProfile(
        fields.host,
        fields.port,
        fields.user,
        fields.key,
        fields.pool,
        fields.network,
        fields.gateway,
        fields.dns,
        fields.ipRange,
        fields.guestKey,
        fields.owner,
        mode,
        fields.images,
        defaults,
        limits,
        mac == null
            ? null
            : new Mac(mac.directory, mac.architecture, mac.acceleration, mac.qemuPrefix));
  }

  static <T> T readYaml(Path file, Class<T> type, String label) throws IOException {
    ObjectMapper yaml =
        new ObjectMapper(new YAMLFactory())
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT)
            .setDefaultSetterInfo(JsonSetter.Value.construct(Nulls.FAIL, Nulls.FAIL));
    yaml.coercionConfigFor(LogicalType.Integer)
        .setCoercion(CoercionInputShape.String, CoercionAction.Fail);
    yaml.coercionConfigFor(LogicalType.Textual)
        .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail);
    T fields;
    try {
      fields = yaml.readValue(file.toFile(), type);
    } catch (JsonMappingException e) {
      String path =
          e.getPath().stream()
              .map(JsonMappingException.Reference::getFieldName)
              .filter(name -> name != null && name.matches(NAME))
              .collect(Collectors.joining("."));
      throw new IllegalArgumentException(
          "Invalid sandbox " + label + " field " + path + " (check name and type)");
    } catch (JsonProcessingException e) {
      throw new IllegalArgumentException(
          "Invalid sandbox YAML (use one document with unique keys)");
    }
    require(fields != null, "Sandbox " + label + " must be a mapping");
    return fields;
  }

  public SandboxProfile {
    if (macos != null && host == null) {
      require(user == null && key == null && port == 22, "Set host for remote macos access");
    } else {
      checkHost(host, port, user, key);
    }
    checkPath("guestKey", guestKey);
    checkName("pool", pool);
    checkName("network", network);
    checkName("owner", owner);
    require(images != null && !images.isEmpty(), "images must define at least one OS alias");
    images.forEach(
        (os, image) -> {
          checkName("images alias", os);
          require(
              image != null
                  && image.matches(NAME + "\\.qcow2")
                  && !image.matches("sb-[0-9a-f]{32}\\.qcow2"),
              "images must reference base qcow2 filenames in the pool");
        });
    images = Map.copyOf(images);
    if (macos == null) AddressPool.parse(ipRange, gateway);
    dns = List.copyOf(dns);
    dns.forEach(address -> AddressPool.ipv4("dns", address));
    checkNumber("limits.maxVMs", limits.maxVMs, 1, 4096);
    checkNumber("limits.maxCpu", limits.maxCpu, 1, 128);
    checkNumber("limits.maxRam", limits.maxRam, 256, 1048576);
    checkNumber("limits.maxDisk", limits.maxDisk, 1, Integer.MAX_VALUE);
    validate(defaults, limits, "defaults.");
  }

  private static void checkHost(String host, int port, String user, String key) {
    require(hostname(host), "host must be a hostname or IPv4 address");
    if (host.matches("[0-9.]+")) AddressPool.ipv4("host", host);
    checkNumber("port", port, 1, 65535);
    require(
        user != null && user.matches("[A-Za-z_][A-Za-z0-9_.-]{0,31}"),
        "user must be an SSH username");
    checkPath("key", key);
  }

  static boolean hostname(String name) {
    return name != null && name.length() <= 253 && name.matches(LABEL + "(?:\\." + LABEL + ")*");
  }

  private static void checkPath(String field, String value) {
    require(
        value != null
            && value.matches(KEY_PATH)
            && !value.endsWith("/")
            && Path.of(value).normalize().toString().equals(value),
        field
            + " must be an absolute "
            + (field.startsWith("macos.") ? "" : "SSH key ")
            + "path without traversal, spaces or shell syntax");
  }

  static void checkName(String field, String value) {
    require(
        value != null && value.matches(NAME),
        field + " must start with a letter or digit and use letters, digits, '.', '_' or '-'");
  }

  /** Resolves overrides against policy before creating resources. */
  public Specs resolve(String os, Integer cpu, Integer ram, Integer disk, String ttl) {
    require(os != null && images.containsKey(os), "--os must name an alias in images");
    Specs specs =
        new Specs(
            cpu == null ? defaults.cpu : cpu,
            ram == null ? defaults.ram : ram,
            disk == null ? defaults.disk : disk,
            ttl == null ? defaults.ttl : duration(ttl),
            cpuMode);
    validate(specs, limits, "--");
    return specs;
  }

  private static void validate(Specs specs, Limits limits, String prefix) {
    checkNumber(prefix + "cpu", specs.cpu, 1, limits.maxCpu);
    checkNumber(prefix + "ram", specs.ram, 256, limits.maxRam);
    checkNumber(prefix + "disk", specs.disk, 1, limits.maxDisk);
    require(
        !specs.ttl.isZero() && !specs.ttl.isNegative() && specs.ttl.compareTo(limits.maxTtl) <= 0,
        prefix + "ttl must be positive and within limits.maxTtl");
  }

  private static void checkNumber(String field, int number, int min, int max) {
    require(number >= min && number <= max, field + " must be between " + min + " and " + max);
  }

  /** Parses a positive integral number of seconds, minutes, hours or days. */
  public static Duration duration(String value) {
    return parseDuration("--ttl", value);
  }

  private static Duration parseDuration(String field, String value) {
    require(
        value != null && value.matches("[1-9][0-9]{0,9}[smhd]"),
        field + " must be a positive duration such as 30s, 5m, 2h or 1d");
    long n = Long.parseLong(value.substring(0, value.length() - 1));
    return switch (value.charAt(value.length() - 1)) {
      case 'd' -> Duration.ofDays(n);
      case 'h' -> Duration.ofHours(n);
      case 'm' -> Duration.ofMinutes(n);
      default -> Duration.ofSeconds(n);
    };
  }

  /** Enumerates the reserved guest CIDRs, lowest first. */
  public List<String> addresses() {
    if (macos != null) return List.of();
    AddressPool pool = AddressPool.parse(ipRange, gateway);
    return LongStream.rangeClosed(pool.start, pool.end)
        .mapToObj(
            ip ->
                (ip >>> 24)
                    + "."
                    + ((ip >>> 16) & 255)
                    + "."
                    + ((ip >>> 8) & 255)
                    + "."
                    + (ip & 255)
                    + "/"
                    + pool.prefix)
        .toList();
  }

  private record AddressPool(long start, long end, int prefix) {
    static AddressPool parse(String range, String gateway) {
      require(
          range != null && range.matches("[0-9.]{7,15}-[0-9.]{7,15}/[1-9][0-9]?"),
          "ipRange must use first-last/prefix, e.g. 192.0.2.2-192.0.2.20/24");
      String[] parts = range.split("[-/]");
      long start = ipv4("ipRange", parts[0]);
      long end = ipv4("ipRange", parts[1]);
      int prefix = Integer.parseInt(parts[2]);
      checkNumber("ipRange prefix", prefix, 1, 30);
      long size = 1L << (32 - prefix);
      long network = start & -size;
      long broadcast = network + size - 1;
      require(
          start <= end && end - start < 4096 && start > network && end < broadcast,
          "ipRange must contain 1 to 4096 usable addresses within one subnet");
      if (gateway != null) {
        long router = ipv4("gateway", gateway);
        require(
            network < router && router < broadcast && (router < start || router > end),
            "gateway must be in the subnet and outside ipRange");
      }
      return new AddressPool(start, end, prefix);
    }

    private static long ipv4(String field, String value) {
      String[] octets = value.split("\\.", -1);
      String message = field + " must use unicast IPv4 addresses";
      require(octets.length == 4, message);
      long result = 0;
      for (String octet : octets) {
        require(octet.matches("0|[1-9][0-9]{0,2}") && Integer.parseInt(octet) <= 255, message);
        result = (result << 8) + Integer.parseInt(octet);
      }
      long first = result >>> 24;
      require(first > 0 && first != 127 && first < 224, message);
      return result;
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new IllegalArgumentException(message);
  }
}
