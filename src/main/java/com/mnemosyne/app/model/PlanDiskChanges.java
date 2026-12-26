package com.mnemosyne.app.model;

import com.mnemosyne.app.model.Plan.DiskAttach;
import com.mnemosyne.app.model.Plan.DiskGrow;
import com.mnemosyne.app.model.Plan.DiskShrink;
import com.mnemosyne.app.model.Plan.Update;
import com.mnemosyne.app.utils.TargetDev;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Compares a managed domain's disks with the inventory. */
final class PlanDiskChanges {

  private PlanDiskChanges() {}

  /**
   * Compares one managed domain's disks with the inventory.
   *
   * <p>Costs nothing beyond the state snapshot the plan is built from. A disk is "already there"
   * when the domain has it — not when a volume of that name exists in the pool, which is a
   * different question and belongs to preflight.
   *
   * <p>Pure, and it has to stay that way: the constructor maps it over every managed domain, and a
   * plan that recorded anything on the side would start losing it the day that stream runs in
   * parallel. Everything this finds travels back in the returned {@link Update}.
   */
  static Update update(Server s, DomainState d) {
    List<String> notes = new ArrayList<>();
    List<DiskAttach> toAttach = diskAttachments(s, d, notes);
    List<DiskGrow> toGrow = new ArrayList<>();
    List<DiskShrink> shrinks = new ArrayList<>();
    sizeDrift(s, d, toGrow, shrinks);
    notes.addAll(unknownDiskNotes(s, d));
    return new Update(
        s, d, toAttach, List.copyOf(toGrow), List.copyOf(shrinks), List.copyOf(notes));
  }

  /**
   * Compares the size of every disk the domain already has with the size the inventory asks for.
   *
   * <p>Only disks that are attached are looked at. One the inventory lists and the domain does not
   * have is an attach, and it is created at the right size to begin with, so there is nothing here
   * to compare it against.
   *
   * <p>The root disk is matched by position and the extra disks by serial, each the way the rest of
   * the code already identifies them, so a renamed VM is measured against the disks it actually
   * has.
   */
  private static void sizeDrift(
      Server s, DomainState d, List<DiskGrow> grow, List<DiskShrink> shrink) {

    d.rootDisk().ifPresent(root -> compareSize("root disk", root, s.getDisk(), grow, shrink));
    for (ExtraDisk e : s.getExtraDisks())
      d.diskFor(e, s.getName())
          .ifPresent(
              disk -> compareSize("disk '" + e.getName() + "'", disk, e.getSize(), grow, shrink));
  }

  /**
   * One disk's size against one inventory figure.
   *
   * <p>A disk whose capacity could not be read is left alone entirely. Treating an unknown size as
   * zero would make every such disk look undersized, and the run would "grow" disks whose real size
   * nobody knows.
   */
  private static void compareSize(
      String label,
      DomainState.Disk disk,
      long wantedGiB,
      List<DiskGrow> grow,
      List<DiskShrink> shrink) {

    if (!disk.capacityKnown()) return;
    long actual = disk.capacityGiB();
    if (actual < wantedGiB)
      grow.add(new DiskGrow(label, disk.target(), disk.path(), actual, wantedGiB));
    else if (actual > wantedGiB) shrink.add(new DiskShrink(label, actual, wantedGiB));
  }

  private static List<DiskAttach> diskAttachments(Server s, DomainState d, List<String> notes) {
    if (s.getExtraDisks().isEmpty()) return List.of();

    List<ExtraDisk> missing =
        s.getExtraDisks().stream().filter(e -> d.diskFor(e, s.getName()).isEmpty()).toList();
    if (missing.isEmpty()) return List.of();

    Set<String> used =
        d.disks().stream()
            .map(DomainState.Disk::target)
            .filter(Objects::nonNull)
            .collect(Collectors.toCollection(LinkedHashSet::new));

    String prefix = TargetDev.prefix(d.disks().isEmpty() ? null : d.disks().get(0).target());
    List<String> targets = TargetDev.allocate(prefix, used, missing.size());

    List<DiskAttach> attach = new ArrayList<>(targets.size());
    for (int i = 0; i < missing.size(); i++) {
      if (i < targets.size()) attach.add(new DiskAttach(missing.get(i), targets.get(i)));
      else
        notes.add(
            String.format(
                "disk '%s': no free target device name on this domain - not attached",
                missing.get(i).getName()));
    }
    return List.copyOf(attach);
  }

  /**
   * Disks attached to the domain that the inventory does not describe.
   *
   * <p>The first file-backed disk is skipped unconditionally: it is the boot disk, and on a domain
   * adopted with {@code --join} its volume can be named anything at all. Everything after it that
   * the inventory does not claim is somebody else's — reported, never touched.
   */
  private static List<String> unknownDiskNotes(Server s, DomainState d) {
    if (d.disks().size() <= 1) return List.of();

    Set<DomainState.Disk> known =
        s.getExtraDisks().stream()
            .map(e -> d.diskFor(e, s.getName()))
            .flatMap(Optional::stream)
            .collect(Collectors.toCollection(LinkedHashSet::new));

    return d.disks().stream()
        .skip(1)
        .filter(disk -> disk.volName() != null && !known.contains(disk))
        .map(
            disk ->
                String.format(
                    "disk '%s' (%s) is not in the inventory - left as is",
                    disk.target() == null ? "?" : disk.target(), disk.volName()))
        .toList();
  }
}
