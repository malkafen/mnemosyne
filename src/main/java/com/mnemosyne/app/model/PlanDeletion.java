package com.mnemosyne.app.model;

import java.util.List;
import java.util.Optional;

/** Determines which volumes to delete and explains which ones to keep. */
final class PlanDeletion {

  private PlanDeletion() {}

  static boolean deletable(
      DomainState d, DomainState.Disk disk, List<DomainState> actual, boolean purgeDisks) {
    return (disk.owned() || (purgeDisks && !PlanReservations.sandboxVolume(disk)))
        && sharedWith(d, disk, actual).isEmpty();
  }

  /** Another domain the volume is attached to, which deleting it would pull the disk from under. */
  private static Optional<String> sharedWith(
      DomainState d, DomainState.Disk disk, List<DomainState> actual) {
    return actual.stream()
        .filter(o -> !d.name().equals(o.name()) && o.diskPaths().contains(disk.path()))
        .map(DomainState::name)
        .findFirst();
  }

  static String keptLine(DomainState d, DomainState.Disk disk, List<DomainState> actual) {
    return sharedWith(d, disk, actual)
        .map(o -> String.format("%s - also attached to '%s', left as is", disk.path(), o))
        .or(
            () ->
                PlanReservations.sandboxVolume(disk)
                    ? Optional.of(disk.path() + " - sandbox volume, left as is")
                    : Optional.empty())
        .orElse(
            disk.path()
                + (d.reused(disk.path())
                    ? " - found in the pool and reused by mnemosyne, not created by it"
                    : " - not created by mnemosyne")
                + ", left as is (--purge-disks deletes it)");
  }
}
