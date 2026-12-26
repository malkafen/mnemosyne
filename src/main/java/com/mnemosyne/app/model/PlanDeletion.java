package com.mnemosyne.app.model;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Determines which volumes to delete and explains which ones to keep. */
final class PlanDeletion {

  private PlanDeletion() {}

  static Map<String, List<String>> toDelete(
      List<DomainState> gone, List<DomainState> actual, boolean purgeDisks) {
    return gone.stream()
        .collect(
            Collectors.toMap(
                d -> d.name(),
                d ->
                    d.disks().stream()
                        .filter(disk -> deletable(d, disk, actual, purgeDisks))
                        .map(DomainState.Disk::path)
                        .toList(),
                (a, b) -> a,
                TreeMap::new));
  }

  static Map<String, List<String>> kept(
      List<DomainState> gone, List<DomainState> actual, boolean purgeDisks) {
    return gone.stream()
        .collect(
            Collectors.toMap(
                d -> d.name(), d -> keptLines(d, actual, purgeDisks), (a, b) -> a, TreeMap::new));
  }

  private static List<String> keptLines(
      DomainState d, List<DomainState> actual, boolean purgeDisks) {
    return Stream.concat(
            d.disks().stream()
                .filter(disk -> !deletable(d, disk, actual, purgeDisks))
                .map(disk -> keptLine(d, disk, actual)),
            Stream.concat(
                d.detachedOwned().stream()
                    .map(p -> p + " - created by mnemosyne but no longer attached, left as is"),
                d.detachedReused().stream()
                    .map(p -> p + " - reused by mnemosyne, no longer attached, left as is")))
        .toList();
  }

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
