package com.mnemosyne.app.libvirt;

import com.mnemosyne.app.exception.*;
import com.mnemosyne.app.model.Preflight;
import com.mnemosyne.app.model.Preflight.Problem;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.utils.XmlUtil;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.libvirt.Connect;
import org.libvirt.Error;
import org.libvirt.LibvirtException;
import org.libvirt.StoragePool;
import org.libvirt.StorageVol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

class StorageOps {

  private static final Logger log = LoggerFactory.getLogger(StorageOps.class);
  private final Connect connect;

  StorageOps(Connect connect) {
    this.connect = connect;
  }

  record VolumeSpec(
      String volumeName, String poolName, String volXml, String cloneSource, long targetCapacity) {
    static final long GIB = 1024L * 1024 * 1024;

    VolumeSpec {
      targetCapacity = targetCapacity * GIB;
    }

    /**
     * A volume with nothing to clone from. The volume XML already states the capacity, so a blank
     * volume is created at its final size and needs no resize — and therefore has no resize to roll
     * back.
     */
    static VolumeSpec blank(String volumeName, String poolName, String volXml) {
      return new VolumeSpec(volumeName, poolName, volXml, null, 0);
    }
  }

  /**
   * A provisioned volume, and whether it was already in the pool.
   *
   * <p>The distinction only matters for reporting, and only for data disks: a reused root disk is a
   * retried creation, but a reused data disk may be the previous life of a VM with the same name,
   * and it arrives in the guest with its old contents. Mnemosyne keeps it — deleting a volume to
   * make a clean one is the one mistake that cannot be undone — and says so.
   */
  record Provisioned(String path, boolean reused) {}

  /** A pool that can be used, and the directory its file-backed volumes live in. */
  record PoolCheck(Optional<Problem> problem, String targetPath) {
    static PoolCheck broken(Problem problem) {
      return new PoolCheck(Optional.of(problem), null);
    }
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

  void deleteVolumes(List<String> diskPaths, String domainName) throws VolumeCleanupException {
    Cleanup cleanup = tryDeleteVolumes(diskPaths, domainName);
    int failed = cleanup.failedPaths().size();
    if (failed > 0) {
      throw new VolumeCleanupException(
          String.format(
              "Failed to delete %d of %d volumes for domain '%s'",
              failed, cleanup.deleted() + failed, domainName));
    }
  }

  record Cleanup(int deleted, List<String> failedPaths) {}

  Cleanup tryDeleteVolumes(List<String> diskPaths, String domainName) {
    if (diskPaths == null || diskPaths.isEmpty()) {
      log.debug("No volumes to delete for domain '{}'", domainName);
      return new Cleanup(0, List.of());
    }
    int deleted = 0;
    List<String> failedPaths = new ArrayList<>();

    for (String path : diskPaths) {
      StorageVol vol = null;
      try {
        vol = connect.storageVolLookupByPath(path);
        if (vol == null) continue;
        vol.delete(0);
        deleted++;
        log.debug("Deleted a volume of domain '{}'", domainName);
      } catch (LibvirtException e) {
        log.debug(
            "Failed to delete a volume of domain '{}'; continuing with the rest", domainName, e);
        failedPaths.add(path);
      } finally {
        if (vol != null) freeVolumeQuietly(vol);
      }
    }
    log.debug("Volume cleanup for domain '{}': {} deleted", domainName, deleted);
    return new Cleanup(deleted, failedPaths);
  }

  /**
   * Clones the root volume from the base image, or hands back the one that is already there.
   *
   * <p>An existing volume is reused, never replaced, and reported as reused: it may be the leftover
   * of a creation that was interrupted, or a disk somebody put there, and Mnemosyne cannot tell the
   * two apart. The caller records it as not its own.
   */
  Provisioned provisionVolume(VolumeSpec spec) throws LibvirtException {
    log.debug(
        "Provisioning volume for domain '{}' in storage pool '{}'",
        spec.volumeName(),
        spec.poolName());
    StoragePool pool = lookupPool(spec.poolName());
    try {
      Optional<String> path =
          findExistingVolumePath(pool, spec.volumeName(), spec.targetCapacity());
      if (path.isPresent()) {
        log.debug("Volume '{}' already exists, reusing it as is", spec.volumeName());
        return new Provisioned(path.get(), true);
      }
      return new Provisioned(newVolume(pool, spec), false);
    } finally {
      freePoolQuietly(pool);
    }
  }

  /**
   * Creates one blank volume, or hands back the one that is already there.
   *
   * <p>Nothing is cloned and nothing is resized: the volume XML carries the capacity, so libvirt
   * makes it the right size in one call. An existing volume of that name is reused rather than
   * replaced — it is the only safe answer, since Mnemosyne cannot know whether it holds data
   * somebody wants — and the caller reports which of the two happened.
   */
  Provisioned provisionBlankVolume(VolumeSpec spec) throws LibvirtException {
    log.debug(
        "Provisioning blank volume '{}' in storage pool '{}'", spec.volumeName(), spec.poolName());
    StoragePool pool = lookupPool(spec.poolName());
    StorageVol vol = null;
    try {
      Optional<String> existing = findExistingVolumePath(pool, spec.volumeName(), 0);
      if (existing.isPresent()) {
        log.debug("Volume '{}' already exists, reusing it as is", spec.volumeName());
        return new Provisioned(existing.get(), true);
      }
      log.trace("Volume XML for '{}':\n{}", spec.volumeName(), spec.volXml());
      vol = pool.storageVolCreateXML(spec.volXml(), 0);
      return new Provisioned(vol.getPath(), false);
    } finally {
      if (vol != null) freeVolumeQuietly(vol);
      freePoolQuietly(pool);
    }
  }

  /**
   * The virtual size of an existing volume, in whole GiB, or empty when it cannot be read.
   *
   * <p>Only used to report a size that no longer matches the inventory. A missing answer therefore
   * costs nothing but the note, which is why a failure is logged and swallowed instead of failing
   * the run.
   */
  OptionalLong capacityGiB(String path) {
    StorageVol vol = null;
    try {
      vol = connect.storageVolLookupByPath(path);
      return OptionalLong.of(vol.getInfo().capacity / VolumeSpec.GIB);
    } catch (LibvirtException e) {
      log.debug("Could not read the capacity of volume '{}': {}", path, e.getMessage(), e);
      return OptionalLong.empty();
    } finally {
      if (vol != null) freeVolumeQuietly(vol);
    }
  }

  /**
   * Grows an existing volume to an absolute size, for a disk whose domain is shut down.
   *
   * <p>libvirt is told the final capacity in bytes rather than a delta, so a resize that is
   * repeated — a retried run, a run that crashed after the resize and before the report — lands on
   * the same number instead of adding to it. No allocation is requested: a sparse qcow2 grows in
   * its own time, which is the behaviour a volume created by Mnemosyne already has.
   *
   * <p>The {@code SHRINK} flag is deliberately not passed, so libvirt itself refuses a size below
   * the current one. The caller checks for that too; this is the backstop that does not depend on
   * the caller being right.
   */
  void growVolume(String path, long targetGiB) throws LibvirtException {
    StorageVol vol = connect.storageVolLookupByPath(path);
    try {
      long bytes = targetGiB * VolumeSpec.GIB;
      log.debug("Resizing volume '{}' to {} bytes ({} GiB)", path, bytes, targetGiB);
      vol.resize(bytes, 0);
    } catch (LibvirtException e) {
      log.debug("Failed to resize volume '{}' to {} GiB", path, targetGiB, e);
      throw e;
    } finally {
      freeVolumeQuietly(vol);
    }
  }

  /**
   * The pool, refreshed if libvirt lets it be.
   *
   * <p>The refresh is a cache warm-up and nothing more: it makes libvirt notice volumes that were
   * put in the pool's directory behind its back, so that one of them is found and reused instead of
   * being clobbered. Everything after it talks to the host either way, which is why a refresh that
   * fails is logged and stepped over rather than costing the VM.
   *
   * <p>It has to be stepped over, too. libvirt refuses to refresh a pool that has an asynchronous
   * job running, and cloning a base image is exactly such a job — so with several VMs being created
   * at once in one pool, the ordinary case is one of them refreshing while another is still
   * copying. Treating that as a failure would make a VM's fate depend on its neighbour's timing,
   * which is the one thing per-VM isolation is for.
   */
  private StoragePool lookupPool(String name) throws LibvirtException {
    StoragePool pool;
    try {
      pool = connect.storagePoolLookupByName(name);
    } catch (LibvirtException e) {
      log.debug("Storage pool '{}' not found: {}", name, e.getMessage(), e);
      throw e;
    }
    try {
      pool.refresh(0);
    } catch (LibvirtException e) {
      log.debug("Storage pool '{}' found, refresh skipped: {}", name, e.getMessage(), e);
    }
    log.debug("Storage pool '{}' ready", name);
    return pool;
  }

  /** Only root volumes have a required size at reuse. Zero skips the capacity check. */
  private Optional<String> findExistingVolumePath(StoragePool pool, String name, long requiredBytes)
      throws LibvirtException {
    StorageVol vol;
    try {
      vol = pool.storageVolLookupByName(name);
    } catch (LibvirtException e) {
      if (e.getError() != null
          && e.getError().getCode() == Error.ErrorNumber.VIR_ERR_NO_STORAGE_VOL) {
        log.debug("Volume '{}' doesn't exist", name);
        return Optional.empty();
      }
      log.debug("Failed to lookup volume '{}': {}", name, e.getMessage(), e);
      throw e;
    }
    try {
      if (requiredBytes > 0) requireRootSize(name, vol.getInfo().capacity, requiredBytes);
      String path = vol.getPath();
      log.debug("Volume '{}' found (path: {})", name, path);
      return Optional.of(path);
    } finally {
      freeVolumeQuietly(vol);
    }
  }

  private static void requireRootSize(String name, long actual, long required) {
    if (actual == required) return;
    String size = actual % VolumeSpec.GIB == 0 ? actual / VolumeSpec.GIB + "G" : actual + " bytes";
    throw new IllegalStateException(
        "cannot reuse '%s' (%s on the host, %dG in the inventory) - match disk to the volume size or choose another VM name"
            .formatted(name, size, required / VolumeSpec.GIB));
  }

  private String newVolume(StoragePool pool, VolumeSpec spec) throws LibvirtException {
    log.trace(
        "Volume XML for '{}' (pool '{}'):\n{}", spec.volumeName(), spec.poolName(), spec.volXml());
    log.debug("Looking up clone source '{}' in pool '{}'", spec.cloneSource(), spec.poolName());
    StorageVol cloneVol = pool.storageVolLookupByName(spec.cloneSource());
    StorageVol newVol = null;

    log.debug(
        "Cloning '{}' -> '{}' in pool '{}'",
        spec.cloneSource(),
        spec.volumeName(),
        spec.poolName());
    try {
      newVol = pool.storageVolCreateXMLFrom(spec.volXml(), cloneVol, 0);
      resizeVolume(newVol, spec);
      return newVol.getPath();
    } finally {
      freeVolumeQuietly(cloneVol);
      if (newVol != null) freeVolumeQuietly(newVol);
    }
  }

  private void resizeVolume(StorageVol vol, VolumeSpec spec) throws LibvirtException {
    log.debug("Resizing volume '{}' to {} bytes", spec.volumeName(), spec.targetCapacity());
    try {
      vol.resize(spec.targetCapacity(), 0);
    } catch (LibvirtException e) {
      log.debug(
          "Failed to resize volume '{}' to {} bytes, rolling back",
          spec.volumeName(),
          spec.targetCapacity(),
          e);
      rollbackVolume(vol, spec);
      throw e;
    }
  }

  private void rollbackVolume(StorageVol vol, VolumeSpec spec) {
    try {
      log.debug("Rolling back: deleting volume '{}'", spec.volumeName());
      vol.delete(0);
      log.debug("Rollback successful: volume '{}' deleted", spec.volumeName());
    } catch (LibvirtException e) {
      log.debug(
          "Rollback failed: could not delete volume '{}': {}",
          spec.volumeName(),
          e.getMessage(),
          e);
    }
  }

  private void freePoolQuietly(StoragePool pool) {
    try {
      pool.free();
    } catch (LibvirtException e) {
      log.debug("Failed to free StoragePool handle; ignoring", e);
    }
  }

  private void freeVolumeQuietly(StorageVol vol) {
    try {
      vol.free();
    } catch (LibvirtException e) {
      log.debug("Failed to free StorageVol handle (domain cleanup); ignoring", e);
    }
  }
}
