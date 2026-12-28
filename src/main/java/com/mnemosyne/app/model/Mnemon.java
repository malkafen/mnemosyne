package com.mnemosyne.app.model;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.mnemosyne.app.config.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;

@Getter
@Setter
public class Mnemon {
  @NotBlank(message = "Group name must not be blank")
  private String group;

  // user and host end up in the libvirt URI as they are: a '?', '&' or '/' in either would add
  // URI parameters of its own (command= runs a program locally), so both are held to their syntax.
  @NotBlank(message = "User must not be blank")
  @Pattern(
      regexp = "^[A-Za-z_][A-Za-z0-9_.-]{0,31}$",
      message =
          "User must be a user name: letters, digits, '_', '.' and '-', not starting with a digit,"
              + " '.' or '-', 32 characters at most")
  private String user;

  @NotBlank(message = "SSH key path must not be blank: set `key` in the group, --key or MNEM_KEY")
  private String key;

  @Min(value = 1, message = "Port must be >= 1")
  @Max(value = 65535, message = "Port must be <= 65535")
  private int port;

  @NotBlank(message = "Host must not be blank")
  @Pattern(regexp = Server.HOSTNAME_PATTERN, message = "Host " + Server.HOSTNAME_MESSAGE)
  private String host;

  @jakarta.validation.Valid @com.fasterxml.jackson.annotation.JsonMerge
  private Templates templates = Templates.defaults();

  public void setTemplates(Templates templates) {
    this.templates = templates == null ? Templates.defaults() : templates;
  }

  @NotBlank(message = "volLookup must not be blank")
  private String volLookup = "noble-server-cloudimg-amd64.img";

  @NotBlank(message = "Cloud-init metadata base URL is required")
  @Pattern(regexp = "^https?://.+", message = "metaUrl must be a valid HTTP/HTTPS URL")
  private String metaUrl = "http://127.0.0.1:80/files/";

  /**
   * The VMs this hypervisor must hold, keyed by server id.
   *
   * <p>An absent, empty or null {@code servers} block is a group of no VMs, not a mistake: it
   * describes the connection and says the host must hold nothing of Mnemosyne's, so an existing
   * group can be emptied down to zero VMs instead of being deleted from the inventory — which would
   * leave its VMs behind, unmanaged and unmentioned. The deletions it implies are in the plan like
   * any other, so nothing is removed that was not printed first.
   */
  @Valid private Map<String, Server> servers = new LinkedHashMap<>();

  /** Kept non-null whatever the YAML says, because every reader iterates it unguarded. */
  public void setServers(Map<String, Server> servers) {
    this.servers = servers == null ? new LinkedHashMap<>() : servers;
  }

  private static final Logger log = LoggerFactory.getLogger(Mnemon.class);

  private static List<Mnemon> readInventory(String path) throws IOException {
    LoaderOptions loaderOptions = new LoaderOptions();
    loaderOptions.setAllowDuplicateKeys(false);
    ObjectMapper mapper =
        new ObjectMapper(YAMLFactory.builder().loaderOptions(loaderOptions).build());
    mapper
        .coercionConfigFor(LogicalType.Integer)
        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
    // `servers:` with nothing under it is an empty scalar, which Jackson otherwise refuses rather
    // than reads as the empty map it means. A group of no VMs has to be writable that way: the
    // alternative is `servers: {}`, which nobody types by hand.
    mapper
        .coercionConfigFor(LogicalType.Map)
        .setCoercion(CoercionInputShape.EmptyString, CoercionAction.AsEmpty);

    List<Mnemon> mnemones;
    try (JsonParser parser = mapper.createParser(new File(path))) {
      mnemones = mapper.readerForListOf(Mnemon.class).readValue(parser);
      if (parser.nextToken() != null) {
        throw new IllegalArgumentException(
            "Inventory contains a second YAML document - use one list of groups");
      }
    } catch (JsonMappingException e) {
      if (e.getPath().isEmpty()) throw e;
      var field = e.getPath().get(e.getPath().size() - 1);
      if (field.getFrom() instanceof Server && "cpuMode".equals(field.getFieldName()))
        throw new IllegalArgumentException(fieldPath(e) + " " + CpuMode.REQUIREMENT);
      if (e instanceof InvalidFormatException format
          && format.getValue() instanceof Number
          && (format.getTargetType() == int.class || format.getTargetType() == long.class))
        throw new IllegalArgumentException(integerFieldError(format));
      throw e;
    }

    // An empty document deserializes to null, not to an empty list.
    if (mnemones == null || mnemones.isEmpty()) {
      throw new IllegalArgumentException("Inventory is empty or defines no groups: " + path);
    }

    return mnemones;
  }

  private static String fieldPath(JsonMappingException error) {
    StringBuilder path = new StringBuilder("inventory");
    for (var part : error.getPath()) {
      if (part.getFieldName() == null) path.append('[').append(part.getIndex()).append(']');
      else path.append('.').append(part.getFieldName());
    }
    return path.toString();
  }

  private static String integerFieldError(InvalidFormatException error) {
    String unit =
        switch (error.getPath().get(error.getPath().size() - 1).getFieldName()) {
          case "cpu" -> " vCPUs";
          case "ram" -> " MiB";
          case "disk", "size" -> " GiB";
          default -> "";
        };
    return fieldPath(error) + " must be a whole number" + (unit.isEmpty() ? "" : " of" + unit);
  }

  public static List<Mnemon> loadMnemones(Config config) throws IOException {
    String path = config.getServersPath();
    log.debug("Loading servers from {}", path);
    List<Mnemon> mnemones = readInventory(path);
    log.debug("Loaded {} groups", mnemones.size());

    for (int index = 0; index < mnemones.size(); index++) {
      Mnemon m = mnemones.get(index);
      if (m == null) {
        throw new IllegalArgumentException(
            "Inventory group at index " + index + " is null - provide a group or remove the entry");
      }

      if (m.getKey() == null || m.getKey().isBlank()) {
        m.setKey(config.getKey());
        log.debug("Group '{}' uses the default SSH key {}", m.getGroup(), config.getKey());
      }

      Templates groupTmpl = m.getTemplates();
      m.getServers()
          .forEach(
              (key, s) -> {
                String location = "Server '" + key + "' in group '" + m.getGroup() + "'";
                if (s == null) {
                  throw new IllegalArgumentException(
                      location + " is null - provide server settings or remove the entry");
                }
                s.setId(key);
                Templates override = s.getTemplates();
                s.setTemplates(override == null ? groupTmpl : override.resolveOver(groupTmpl));

                if (s.getVolLookup() == null) s.setVolLookup(m.getVolLookup());
                if (s.getMetaUrl() == null) s.setMetaUrl(m.getMetaUrl());

                for (ExtraDisk disk : s.getExtraDisks()) {
                  if (disk == null) {
                    throw new IllegalArgumentException(
                        location
                            + " has a null entry in extraDisks - provide disk settings or remove the entry");
                  }
                  if (disk.getPool() == null || disk.getPool().isBlank()) {
                    disk.setPool(s.getPool());
                  }
                }
              });
    }
    return mnemones;
  }
}
