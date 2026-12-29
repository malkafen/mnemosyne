package com.mnemosyne.app.model;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.stream.Collectors;
import lombok.Getter;

@Getter
public final class Plan {

  /**
   * One extra disk the inventory asks for that the domain does not have yet.
   *
   * <p>{@code target} is what the plan predicts the disk will be called in the guest. It is
   * computed from the persistent config, so the reconciler recomputes it against the live domain
   * before attaching — a disk hot-plugged since the last boot occupies a name the stored config
   * does not know about.
   */
  public record DiskAttach(ExtraDisk disk, String target) {}

  /**
   * One disk the inventory wants bigger than it is on the host.
   *
   * <p>Carries both addresses the reconciler might need, because which one it uses depends on the
   * domain's power state: {@code target} for a running domain, whose disk QEMU resizes in place,
   * and {@code path} for a shut-down one, whose volume is resized through the storage pool.
   */
  public record DiskGrow(String label, String target, String path, long fromGiB, long toGiB) {}

  /**
   * One disk the inventory wants smaller than it is on the host.
   *
   * <p>Never acted on, and not a note either: shrinking a disk throws away whatever lives past the
   * new end, and no amount of care makes that recoverable. It stops the run instead, so the
   * operator fixes the inventory rather than discovering later that the two disagree. Carried here
   * rather than reported on the spot so that {@link Plan} stays a pure function.
   */
  public record DiskShrink(String label, long actualGiB, long wantedGiB) {}

  /**
   * An inventory server that would claim a name or a volume reserved for sandbox VMs (see {@link
   * Sandbox}), by creating, adopting, renaming or growing a disk. {@code name} is the domain name
   * it asks for.
   */
  public record Reservation(String name, Preflight.Problem problem) {}

  public record Update(
      Server server,
      DomainState actual,
      List<DiskAttach> toAttach,
      List<DiskGrow> toGrow,
      List<DiskShrink> shrinks,
      List<String> notes) {

    public Update(Server server, DomainState actual) {
      this(server, actual, List.of(), List.of(), List.of(), List.of());
    }

    public boolean nameChanged() {
      return !actual.name().equals(server.getName());
    }

    public boolean cpuChanged() {
      return server.getCpu() != actual.cpu();
    }

    public boolean cpuModeChanged() {
      return server.getCpuMode() != null && !server.getCpuMode().value().equals(actual.cpuMode());
    }

    public boolean ramChanged() {
      return server.getRam() != actual.ram();
    }

    public boolean powerChanged() {
      return server.isLaunch() != actual.active();
    }

    /** An unset {@code autostart} is not desired state, so it never counts as drift. */
    public boolean autostartChanged() {
      return server.getAutostart() != null && server.getAutostart() != actual.autostart();
    }

    /** Whether there is a disk to add. A disk is never removed. */
    public boolean disksChanged() {
      return !toAttach.isEmpty();
    }

    /** Whether a disk the domain already has must get bigger. */
    public boolean growChanged() {
      return !toGrow.isEmpty();
    }

    /**
     * Whether this entry is worth applying, as opposed to only worth mentioning.
     *
     * <p>A shrink is deliberately absent: it is the one piece of drift that is never applied, and
     * counting it here would put the server on the list of things to do.
     */
    boolean actionable() {
      return nameChanged()
          || cpuChanged()
          || cpuModeChanged()
          || ramChanged()
          || autostartChanged()
          || powerChanged()
          || disksChanged()
          || growChanged();
    }

    public String diff() {
      var changes = new StringJoiner(", ");
      if (nameChanged()) changes.add(String.format("name %s->%s", actual.name(), server.getName()));
      if (cpuChanged()) changes.add(String.format("cpu %d->%d", actual.cpu(), server.getCpu()));
      if (cpuModeChanged()) {
        String previous = actual.cpuMode() == null ? "default" : actual.cpuMode();
        changes.add(String.format("cpuMode %s->%s", previous, server.getCpuMode().value()));
      }
      if (ramChanged()) changes.add(String.format("ram %d->%d", actual.ram(), server.getRam()));
      if (autostartChanged())
        changes.add(String.format("autostart %b->%b", actual.autostart(), server.getAutostart()));
      if (powerChanged())
        changes.add(
            String.format("power %s->%s", power(actual.active()), power(server.isLaunch())));
      addDiskChanges(changes);
      return changes.toString();
    }

    private void addDiskChanges(StringJoiner changes) {
      for (DiskAttach a : toAttach)
        changes.add(
            String.format(
                "attach '%s' %dG as %s", a.disk().getName(), a.disk().getSize(), a.target()));
      for (DiskGrow g : toGrow)
        changes.add(String.format("grow %s %dG->%dG", g.label(), g.fromGiB(), g.toGiB()));
    }

    private static String power(boolean on) {
      return on ? "on" : "off";
    }
  }

  /**
   * Servers from config whose name matches an existing unmanaged domain, keyed by server id;
   * adopting takes over that domain.
   */
  private final Map<String, Server> toAdopt;

  /** Managed domains whose CPU, RAM, power, autostart or disk set differs from config. */
  private final Map<String, Update> toUpdate;

  /**
   * Servers from config with no matching domain (managed or adoptable), keyed by server id; to be
   * created.
   */
  private final Map<String, Server> toCreate;

  /** Managed domains absent from config, keyed by VM name, mapped to the volumes to delete. */
  private final Map<String, List<String>> toDelete;

  /**
   * Volumes of the domains in {@link #toDelete} that stay in their pool, keyed by VM name, as the
   * lines the plan prints for them.
   *
   * <p>A volume goes with the VM only when its metadata records it as created by Mnemosyne — or the
   * run says {@code --purge-disks} — and no other domain uses it. A recorded volume that was
   * detached by hand is listed too, and never deleted.
   */
  private final Map<String, List<String>> kept;

  /** Names of all unmanaged domains, including adoptable ones. */
  private final List<String> unmanaged;

  /**
   * Things seen on the host that Mnemosyne will not act on, keyed by server id.
   *
   * <p>This is where every disk decision that is not "add" ends up. A disk the inventory does not
   * mention is never detached and its volume is never deleted — a data disk holds the only copy of
   * whatever is on it, and a wrong guess cannot be undone — so it is reported instead. Silence here
   * would be the dangerous option: the operator would first learn about such a disk from the list
   * of volumes a {@code delete} is about to remove.
   *
   * <p>Derived from the {@link Update} entries rather than collected alongside them, so the two
   * cannot end up telling different stories about the same server.
   */
  private final Map<String, List<String>> notes;

  /**
   * Managed domains of the inventory whose initialization never finished ({@code <mnem:init
   * state='pending'>}), keyed by server id.
   *
   * <p>Their XML may match the inventory to the last byte and they are still not what it describes:
   * cloud-init never confirmed it had configured them. They are shown and left alone — nothing is
   * updated on a VM that was never set up — and they make the run incomplete. What to do with one
   * is the operator's call until Mnemosyne can replace it.
   */
  private final Map<String, DomainState> pendingInit;

  /**
   * Managed domains of the inventory with no {@code <mnem:init>} or a state Mnemosyne does not
   * know, keyed by server id, mapped to the reason. Turned into preflight problems by the caller:
   * Mnemosyne does not guess whether such a VM was ever initialized.
   */
  private final Map<String, String> unknownInit;

  /**
   * Disks the inventory wants smaller than they are, keyed by server id.
   *
   * <p>Separate from {@link #notes} because it is not a note: the caller turns these into preflight
   * problems, which stop the run. Separate from {@link #toUpdate} because there is nothing to apply
   * — a server whose only drift is a shrink has no work to do and must not appear as if it had.
   */
  private final Map<String, List<DiskShrink>> shrinks;

  /**
   * Inventory servers refused because they would claim a sandbox name or volume, keyed by server
   * id. They are left out of {@link #toCreate}, {@link #toAdopt} and {@link #toUpdate}, and the
   * caller turns them into preflight problems, which stop the run.
   */
  private final Map<String, Reservation> reserved;

  public Plan(List<DomainState> actual, Map<String, Server> servers, boolean deleteDisable) {
    this(actual, servers, deleteDisable, false);
  }

  public Plan(
      List<DomainState> actual,
      Map<String, Server> servers,
      boolean deleteDisable,
      boolean purgeDisks) {

    HashMap<String, DomainState> managedById = new HashMap<>();
    HashMap<String, DomainState> unmanagedByName = new HashMap<>();
    indexDomains(actual, managedById, unmanagedByName);
    checkUniqueServerNames(servers);

    this.reserved = new TreeMap<>();
    PlanReservations.reserveNamesAndVolumes(servers, managedById, unmanagedByName, reserved);
    this.toCreate = toCreate(servers, managedById, unmanagedByName, reserved);

    List<DomainState> inInventory =
        managedById.values().stream().filter(d -> servers.containsKey(d.serverId())).toList();
    this.pendingInit = PlanUpdates.pendingInit(inInventory);
    this.unknownInit = PlanUpdates.unknownInit(inInventory);

    // Every managed domain the inventory knows, diffed once. The maps below are derived from this
    // list rather than filled in as it is built: update() stays a pure function, so nothing here
    // depends on the pipeline running sequentially, in order, or exactly once per element.
    // A pending VM is not diffed at all: nothing on it is updated, so there is nothing to show.
    List<Update> matched =
        inInventory.stream()
            .filter(d -> !pendingInit.containsKey(d.serverId()))
            .map(d -> PlanDiskChanges.update(servers.get(d.serverId()), d))
            .toList();
    PlanReservations.reserveSandboxGrowth(actual, matched, reserved);

    // Notes are kept for every matched domain, including the ones with no work to do, which is
    // why they are collected before `actionable` filters anything out.
    this.notes = PlanUpdates.notes(matched);
    this.shrinks = PlanUpdates.shrinks(matched);
    this.toUpdate = PlanUpdates.toUpdate(matched, reserved);

    List<DomainState> gone =
        deleteDisable
            ? List.of()
            : managedById.values().stream()
                .filter(d -> !servers.containsKey(d.serverId()))
                .toList();
    this.toDelete = PlanDeletion.toDelete(gone, actual, purgeDisks);
    this.kept = PlanDeletion.kept(gone, actual, purgeDisks);

    this.toAdopt = toAdopt(servers, managedById, unmanagedByName, reserved);
    this.unmanaged = unmanagedByName.values().stream().map(d -> d.name()).sorted().toList();
  }

  private static void indexDomains(
      List<DomainState> actual,
      Map<String, DomainState> managedById,
      Map<String, DomainState> unmanagedByName) {
    for (DomainState d : actual) {
      if (d.managed()) {
        DomainState previous = managedById.putIfAbsent(d.serverId(), d);
        if (previous != null)
          throw new IllegalArgumentException(
              "Duplicate serverId '"
                  + d.serverId()
                  + "' on domains '"
                  + previous.name()
                  + "' and '"
                  + d.name()
                  + "' - resolve the conflicting metadata");
      } else unmanagedByName.put(d.name(), d);
    }
  }

  private static void checkUniqueServerNames(Map<String, Server> servers) {
    Set<String> requestedNames = new LinkedHashSet<>();
    for (Server server : servers.values()) {
      if (!requestedNames.add(server.getName()))
        throw new IllegalArgumentException(
            "Duplicate server name '" + server.getName() + "' - choose a unique name");
    }
  }

  private static Map<String, Server> toCreate(
      Map<String, Server> servers,
      Map<String, DomainState> managedById,
      Map<String, DomainState> unmanagedByName,
      Map<String, Reservation> reserved) {
    return servers.entrySet().stream()
        .filter(e -> !reserved.containsKey(e.getKey()))
        .filter(e -> !managedById.containsKey(e.getKey()))
        .filter(e -> !unmanagedByName.containsKey(e.getValue().getName()))
        .collect(Collectors.toMap(e -> e.getKey(), e -> e.getValue(), (a, b) -> a, TreeMap::new));
  }

  private static Map<String, Server> toAdopt(
      Map<String, Server> servers,
      Map<String, DomainState> managedById,
      Map<String, DomainState> unmanagedByName,
      Map<String, Reservation> reserved) {
    return servers.entrySet().stream()
        .filter(e -> !reserved.containsKey(e.getKey()))
        .filter(e -> !managedById.containsKey(e.getKey()))
        .filter(e -> unmanagedByName.containsKey(e.getValue().getName()))
        .collect(Collectors.toMap(e -> e.getKey(), e -> e.getValue(), (a, b) -> a, TreeMap::new));
  }

  /**
   * The preflight result is printed with the plan rather than after it: a VM whose pool, image,
   * network or template is missing is listed as {@code blocked} instead of {@code create}, so the
   * plan shows what would actually happen and why it would not.
   *
   * <p>An entry preflight refused is printed as {@code blocked} wherever it would otherwise have
   * appeared — a creation, an update or a bare note — because the run will not carry it out, and a
   * plan that still showed it as {@code update} would be describing something that is not going to
   * happen.
   */
  public void print(String group, boolean isJoin, Preflight preflight) {
    new PlanPrinter(this).print(group, isJoin, preflight);
  }
}
