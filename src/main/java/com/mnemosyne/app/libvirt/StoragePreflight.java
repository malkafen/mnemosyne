package com.mnemosyne.app.libvirt;

import static com.mnemosyne.app.libvirt.StorageOps.findExistingVolumePath;
import static com.mnemosyne.app.libvirt.StorageOps.freePoolQuietly;

import com.mnemosyne.app.libvirt.StorageOps.PoolCheck;
import com.mnemosyne.app.libvirt.StorageOps.VolumeSpec;
import com.mnemosyne.app.model.Preflight;
import com.mnemosyne.app.model.Preflight.Problem;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.utils.XmlUtil;
import java.util.List;
import java.util.Optional;
import org.libvirt.Connect;
import org.libvirt.LibvirtException;
import org.libvirt.StoragePool;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class StoragePreflight {
  private static final Logger log = LoggerFactory.getLogger(StorageOps.class);
  private final Connect connect;

  StoragePreflight(Connect connect) {
    this.connect = connect;
  }

  /**
   * Read-only check that a pool can hold a new volume: it exists and it is running. No base image
   * is looked up, because a blank data disk is not cloned from one.
   *
   * <p>The pool's {@code <target><path>} comes back with it. Preflight needs it to tell whether a
   * volume name it is about to use is already attached to another domain, and comparing full paths
   * is what keeps two pools that happen to hold a same-named volume apart.
   */
  PoolCheck checkPool(String poolName) {
    StoragePool pool;
    try {
      pool = connect.storagePoolLookupByName(poolName);
    } catch (LibvirtException e) {
      log.debug("Preflight: storage pool '{}' not found: {}", poolName, e.getMessage(), e);
      return PoolCheck.broken(new Problem("pool '" + poolName + "'", "not found on the host"));
    }
    try {
      if (pool.isActive() != 1) {
        return PoolCheck.broken(
            new Problem("pool '" + poolName + "'", "not running; start it with virsh pool-start"));
      }
      return new PoolCheck(Optional.empty(), poolTargetPath(pool, poolName));
    } catch (LibvirtException e) {
      log.debug("Preflight: checking pool '{}' failed: {}", poolName, e.getMessage(), e);
      return PoolCheck.broken(new Problem("pool '" + poolName + "'", cause(e)));
    } finally {
      freePoolQuietly(pool);
    }
  }

  /**
   * The pool's target directory, or null when it has none or cannot be read. Null is not an error
   * here: a pool without a local path (iscsi, rbd) simply cannot be checked for path collisions,
   * and the checks that use it skip what they cannot see rather than guessing.
   */
  private String poolTargetPath(StoragePool pool, String poolName) {
    try {
      String path = XmlUtil.poolTargetPath(pool.getXMLDesc(0));
      if (path == null) log.debug("Pool '{}' declares no <target><path>", poolName);
      return path;
    } catch (LibvirtException | RuntimeException e) {
      log.debug("Could not read the target path of pool '{}': {}", poolName, e.getMessage(), e);
      return null;
    }
  }

  /** The supplied servers must share one pool and base image. */
  void checkRootVolumes(List<Server> servers, Preflight preflight) {
    Server first = servers.get(0);
    String poolName = first.getPool();
    String image = first.getVolLookup();
    List<String> ids = servers.stream().map(Server::getId).toList();
    StoragePool pool;
    try {
      pool = connect.storagePoolLookupByName(poolName);
    } catch (LibvirtException e) {
      log.debug("Preflight: storage pool '{}' not found: {}", poolName, e.getMessage(), e);
      preflight.add(new Problem("pool '" + poolName + "'", "not found on the host"), ids);
      return;
    }
    try {
      if (pool.isActive() != 1) {
        preflight.add(
            new Problem("pool '" + poolName + "'", "not running; start it with virsh pool-start"),
            ids);
        return;
      }
      if (!hasBaseImage(pool, image)) {
        preflight.add(
            new Problem("image '" + image + "'", "not found in pool '" + poolName + "'"), ids);
        return;
      }
      for (Server server : servers) checkReusableRoot(pool, server, preflight);
    } catch (LibvirtException e) {
      log.debug("Preflight: checking pool '{}' failed: {}", poolName, e.getMessage(), e);
      preflight.add(new Problem("pool '" + poolName + "'", cause(e)), ids);
    } finally {
      freePoolQuietly(pool);
    }
  }

  private boolean hasBaseImage(StoragePool pool, String image) throws LibvirtException {
    if (findExistingVolumePath(pool, image, 0).isPresent()) return true;
    log.debug("Preflight: base image '{}' not in the pool cache, refreshing", image);
    pool.refresh(0);
    return findExistingVolumePath(pool, image, 0).isPresent();
  }

  private void checkReusableRoot(StoragePool pool, Server server, Preflight preflight) {
    try {
      findExistingVolumePath(pool, server.getVolName(), server.getDisk() * VolumeSpec.GIB);
    } catch (LibvirtException e) {
      preflight.add(
          new Problem(
              "root volume '" + server.getVolName() + "'", "cannot be checked - " + cause(e)),
          server.getId());
    } catch (IllegalStateException e) {
      preflight.add(
          new Problem("root disk of '" + server.getId() + "'", e.getMessage()), server.getId());
    }
  }

  private static String cause(LibvirtException e) {
    String msg = e.getMessage();
    return (msg == null || msg.isBlank()) ? e.getClass().getSimpleName() : msg.trim();
  }
}
