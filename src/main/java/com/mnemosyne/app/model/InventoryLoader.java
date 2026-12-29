package com.mnemosyne.app.model;

import com.mnemosyne.app.config.Config;
import java.io.IOException;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class InventoryLoader {
  private static final Logger log = LoggerFactory.getLogger(Mnemon.class);

  private InventoryLoader() {}

  static List<Mnemon> load(Config config) throws IOException {
    String path = config.getServersPath();
    log.debug("Loading servers from {}", path);
    List<Mnemon> mnemones = InventoryReader.read(path);
    log.debug("Loaded {} groups", mnemones.size());
    for (int index = 0; index < mnemones.size(); index++) {
      loadGroup(mnemones.get(index), index, config);
    }
    return mnemones;
  }

  private static void loadGroup(Mnemon group, int index, Config config) {
    if (group == null) {
      throw new IllegalArgumentException(
          "Inventory group at index " + index + " is null - provide a group or remove the entry");
    }
    if (group.getKey() == null || group.getKey().isBlank()) {
      group.setKey(config.getKey());
      log.debug("Group '{}' uses the default SSH key {}", group.getGroup(), config.getKey());
    }
    group.getServers().forEach((key, server) -> loadServer(group, key, server));
  }

  private static void loadServer(Mnemon group, String key, Server server) {
    String location = "Server '" + key + "' in group '" + group.getGroup() + "'";
    if (server == null) {
      throw new IllegalArgumentException(
          location + " is null - provide server settings or remove the entry");
    }
    server.setId(key);
    Templates groupTemplates = group.getTemplates();
    Templates override = server.getTemplates();
    server.setTemplates(override == null ? groupTemplates : override.resolveOver(groupTemplates));
    if (server.getVolLookup() == null) server.setVolLookup(group.getVolLookup());
    if (server.getMetaUrl() == null) server.setMetaUrl(group.getMetaUrl());
    loadDisks(server, location);
  }

  private static void loadDisks(Server server, String location) {
    for (ExtraDisk disk : server.getExtraDisks()) {
      if (disk == null) {
        throw new IllegalArgumentException(
            location
                + " has a null entry in extraDisks - provide disk settings or remove the entry");
      }
      if (disk.getPool() == null || disk.getPool().isBlank()) {
        disk.setPool(server.getPool());
      }
    }
  }
}
