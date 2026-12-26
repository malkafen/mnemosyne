package com.mnemosyne.app.libvirt;

import com.mnemosyne.app.libvirt.StorageOps.Provisioned;
import com.mnemosyne.app.libvirt.StorageOps.VolumeSpec;
import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.ExtraDisk;
import com.mnemosyne.app.model.Plan;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.utils.TargetDev;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.libvirt.LibvirtException;

/** Attaches and grows disks for existing domains. */
final class HarmoniaDiskOps {

  /**
   * What the report says about a volume that was already in the pool. It is attached as it is, and
   * recorded as reused rather than created, so deleting the VM leaves it behind.
   */
  static final String REUSED_NOTE =
      "reused existing volume - not created by mnemosyne, kept when the VM is deleted";

  private final StorageOps storageOps;

  HarmoniaDiskOps(StorageOps storageOps) {
    this.storageOps = storageOps;
  }

  /**
   * Adds the disks an existing VM is missing, and returns one line per disk for the report.
   *
   * <p>Target names are recomputed here rather than taken from the plan. The plan reads the stored
   * config; a disk hot-plugged into the running guest since its last boot is only in the live
   * definition, and reusing its name would attach the new disk on top of it.
   *
   * <p>There is no rollback. A volume created here whose attach then fails is left where it is: the
   * next run sees the disk still missing from the domain, finds the volume, reuses it and attaches
   * it. Deleting it to "clean up" is the one step that could destroy data somebody wanted, and
   * retrying costs nothing.
   */
  List<String> attachDisks(Plan.Update u, DomainOps ops, String name, boolean live)
      throws LibvirtException {
    if (!u.disksChanged()) return List.of();

    Server s = u.server();

    Set<String> used = collectUsedTargets(u, ops, name);
    String prefix =
        TargetDev.prefix(u.actual().disks().isEmpty() ? null : u.actual().disks().get(0).target());

    List<String> lines = new ArrayList<>();
    // The whole record is rewritten, so the volumes detached by hand are carried over: they are
    // still Mnemosyne's, and dropping them would make them vanish from the plan. The reused list
    // is carried over whole for the same reason.
    List<String> owned = new ArrayList<>(u.actual().ownedPaths());
    owned.addAll(u.actual().detachedOwned());
    List<String> reused = new ArrayList<>(u.actual().reusedPaths());
    for (Plan.DiskAttach attach : u.toAttach()) {
      ExtraDisk disk = attach.disk();
      List<String> free = TargetDev.allocate(prefix, used, 1);
      if (free.isEmpty()) {
        lines.add(
            String.format(
                "%s: no free target device name on this domain - not attached", disk.getName()));
        continue;
      }
      String target = free.get(0);

      Provisioned volume = provisionExtraVolume(s, disk);

      // Recorded before the attach: a failed attach is retried with this same volume next run,
      // and a volume that was never recorded would be left behind when the VM is deleted. A volume
      // already on either list keeps its place: the retry finds the volume this VM created last
      // time, and that one is still its own.
      if (recordVolumeIfNew(volume, owned, reused)) {
        ops.writeMetadata(name, s.buildMnemosyneMetadataXml(owned, reused, u.actual().init()));
      }

      boolean hotPlugged =
          ops.attachDisk(name, s.buildExtraDiskXml(disk, target, volume.path()), live);

      used.add(target);
      lines.add(diskLine(disk, target, volume, live && !hotPlugged));
    }
    return lines;
  }

  private static Set<String> collectUsedTargets(Plan.Update u, DomainOps ops, String name)
      throws LibvirtException {
    Set<String> used = new LinkedHashSet<>(ops.usedDiskTargets(name));
    u.actual().disks().stream()
        .map(DomainState.Disk::target)
        .filter(Objects::nonNull)
        .forEach(used::add);
    return used;
  }

  private Provisioned provisionExtraVolume(Server s, ExtraDisk disk) throws LibvirtException {
    return storageOps.provisionBlankVolume(
        VolumeSpec.blank(disk.volName(s.getName()), disk.getPool(), s.buildExtraVolumeXml(disk)));
  }

  private static boolean recordVolumeIfNew(
      Provisioned volume, List<String> owned, List<String> reused) {
    if (!owned.contains(volume.path()) && !reused.contains(volume.path())) {
      (volume.reused() ? reused : owned).add(volume.path());
      return true;
    }
    return false;
  }

  /**
   * Grows the disks the inventory wants bigger, and returns one line per disk for the report.
   *
   * <p>Which call does the work depends on the domain's power state, and the hypervisor does all of
   * it either way. A running domain is resized through QEMU, which grows the image and raises a
   * capacity-change event on the virtio device, so the guest has the new size immediately. A
   * shut-down domain has no QEMU to ask, so its volume is resized in the storage pool and the guest
   * finds the new size when it next boots.
   *
   * <p>There is no rollback, and there can be none: a qcow2 that has grown cannot be put back
   * without risking whatever was written in the meantime. It costs nothing, because both calls set
   * an absolute size rather than a delta — a run that died between the resize and its report leaves
   * a disk the next run simply finds already correct.
   *
   * <p>What happens inside the guest is deliberately not attempted. The partition table and the
   * filesystem on it belong to whoever administers that server, and a run that grew them would be
   * guessing at a layout it has never seen.
   */
  List<String> growDisks(Plan.Update u, DomainOps ops, String name, boolean live)
      throws LibvirtException {
    if (!u.growChanged()) return List.of();

    List<String> lines = new ArrayList<>();
    for (Plan.DiskGrow g : u.toGrow()) {
      if (live && g.target() != null) {
        ops.blockResize(name, g.target(), g.toGiB());
      } else if (!live && g.path() != null) {
        storageOps.growVolume(g.path(), g.toGiB());
      } else {
        // A running disk with no target device name, or a stopped one with no file behind it.
        // Neither can be addressed, and neither is worth guessing about.
        lines.add(String.format("%s: no way to address this disk - not resized", g.label()));
        continue;
      }
      lines.add(
          String.format(
              "%s grown %dG->%dG%s",
              g.label(),
              g.fromGiB(),
              g.toGiB(),
              live ? "" : " (the guest sees it at its next boot)"));
    }
    if (!lines.isEmpty())
      lines.add("the guest's partition and filesystem are untouched - extend them yourself");
    return lines;
  }

  /**
   * One report line per disk. Both notes it can carry matter to the operator: {@code reused} says
   * the disk is not blank, and {@code afterRestart} says the guest cannot see it until the domain
   * is stopped and started again.
   */
  private static String diskLine(
      ExtraDisk disk, String target, Provisioned volume, boolean afterRestart) {
    StringBuilder sb = new StringBuilder();
    // The size is already on the update line; what this adds is the target the disk really got,
    // which may differ from the plan's guess, plus whatever the operator has to know about it.
    sb.append(String.format("%s %s in pool '%s'", target, disk.getName(), disk.getPool()));
    if (volume.reused()) sb.append(" (").append(REUSED_NOTE).append(")");
    // "power cycle", not "restart": a device that only made it into the persistent config appears
    // when the domain is stopped and started again. A reboot from inside the guest keeps the same
    // QEMU process, and therefore the same devices it was launched with, so it changes nothing.
    if (afterRestart) sb.append(" (applies after power cycle)");
    return sb.toString();
  }
}
