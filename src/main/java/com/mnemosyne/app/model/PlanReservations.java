package com.mnemosyne.app.model;

import com.mnemosyne.app.model.Plan.DiskGrow;
import com.mnemosyne.app.model.Plan.Reservation;
import com.mnemosyne.app.model.Plan.Update;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Checks domain names and volumes reserved for sandbox VMs. */
final class PlanReservations {

  private static final String RESERVED_NAME =
      "is reserved for sandbox VMs (sb-<32 hex>) - choose another name";

  private PlanReservations() {}

  static void reserveNamesAndVolumes(
      Map<String, Server> servers,
      Map<String, DomainState> managedById,
      Map<String, DomainState> unmanagedByName,
      Map<String, Reservation> reserved) {
    servers.forEach(
        (id, s) ->
            reservation(s, managedById.get(id), unmanagedByName.get(s.getName()))
                .ifPresent(r -> reserved.put(id, r)));
  }

  static void reserveSandboxGrowth(
      List<DomainState> actual, List<Update> matched, Map<String, Reservation> reserved) {
    Set<String> sandboxPaths =
        actual.stream()
            .filter(DomainState::sandbox)
            .flatMap(d -> d.diskPaths().stream())
            .collect(Collectors.toSet());
    for (Update u : matched) {
      for (DiskGrow disk : u.toGrow()) {
        if (sandboxPaths.contains(disk.path())
            || u.actual().disks().stream()
                .anyMatch(d -> sandboxVolume(d) && Objects.equals(d.path(), disk.path()))) {
          reserved.putIfAbsent(
              u.server().getId(),
              new Reservation(
                  u.server().getName(),
                  new Preflight.Problem(
                      "volume '" + disk.path() + "'",
                      "cannot grow a sandbox disk - check the attachment")));
        }
      }
    }
  }

  /**
   * Why a server must not go ahead because it would claim a sandbox VM's name or volume, or empty.
   *
   * <p>A managed domain keeps whatever name it already has, so the inventory goes on managing it;
   * only a name it would be renamed to is checked here. A base image is used only at creation.
   *
   * @param managed the managed domain with this server's id, or null
   * @param holder the unmanaged domain holding this server's name, or null
   */
  static Optional<Reservation> reservation(Server s, DomainState managed, DomainState holder) {
    String name = s.getName();
    Preflight.Problem nameProblem = new Preflight.Problem("name '" + name + "'", RESERVED_NAME);
    if (managed != null)
      return managed.name().equals(name) || !Sandbox.reservedName(name)
          ? Optional.empty()
          : Optional.of(new Reservation(name, nameProblem));
    if (Sandbox.reservedName(name)) return Optional.of(new Reservation(name, nameProblem));
    if (holder != null && holder.sandbox())
      return Optional.of(
          new Reservation(
              name,
              new Preflight.Problem(
                  "name '" + name + "'", "is held by a sandbox VM - choose another name")));
    if (holder != null)
      return holder.disks().stream()
          .map(DomainState.Disk::volName)
          .filter(Sandbox::reservedVolume)
          .findFirst()
          .map(
              v ->
                  new Reservation(
                      name,
                      new Preflight.Problem(
                          "volume '" + v + "'",
                          "cannot adopt a domain with a sandbox disk - check the attachment")));
    if (Sandbox.reservedVolume(s.getVolLookup()))
      return Optional.of(
          new Reservation(
              name,
              new Preflight.Problem(
                  "volLookup '" + s.getVolLookup() + "'",
                  "is reserved for sandbox VMs - choose another base image")));
    return Stream.concat(Stream.of(s.getVolName()), s.extraVolNames().stream())
        .filter(Sandbox::reservedVolume)
        .findFirst()
        .map(
            v ->
                new Reservation(
                    name,
                    new Preflight.Problem(
                        "volume '" + v + "'",
                        "is reserved for sandbox VMs - choose another server or disk name")));
  }

  /** A sandbox volume Mnemosyne did not create; {@code --purge-disks} never deletes one. */
  static boolean sandboxVolume(DomainState.Disk disk) {
    return !disk.owned() && Sandbox.reservedVolume(disk.volName());
  }
}
