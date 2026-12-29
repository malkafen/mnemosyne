package com.mnemosyne.app.model;

import com.mnemosyne.app.config.*;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;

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

  public static List<Mnemon> loadMnemones(Config config) throws IOException {
    return InventoryLoader.load(config);
  }
}
