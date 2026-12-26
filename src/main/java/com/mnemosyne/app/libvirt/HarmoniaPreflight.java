package com.mnemosyne.app.libvirt;

import com.mnemosyne.app.libvirt.StorageOps.PoolCheck;
import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.ExtraDisk;
import com.mnemosyne.app.model.Plan;
import com.mnemosyne.app.model.Preflight;
import com.mnemosyne.app.model.Server;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Checks the group plan and adoption candidates before applying changes. */
final class HarmoniaPreflight {

  private static final Logger log = LoggerFactory.getLogger(Harmonia.class);

  static final String RENAME_WITH_DISK_GROWTH =
      "Apply the VM rename and disk growth in separate runs; keep existing disk sizes for the rename";

  private final String group;
  private final Plan plan;
  private final List<DomainState> actual;
  private final StorageOps storageOps;
  private final NetworkOps networkOps;

  HarmoniaPreflight(
      String group,
      Plan plan,
      List<DomainState> actual,
      StorageOps storageOps,
      NetworkOps networkOps) {
    this.group = group;
    this.plan = plan;
    this.actual = actual;
    this.storageOps = storageOps;
    this.networkOps = networkOps;
  }

  Preflight preflight() {
    Preflight preflight = new Preflight();
    if (this.plan == null) {
      log.debug("[ {} ] nothing to check (no plan)", group);
      return preflight;
    }
    checkRenames(preflight);
    refuseShrinks(preflight);
    refuseUnknownInit(preflight);
    this.plan.getReserved().forEach((id, r) -> preflight.add(r.problem(), id));

    List<Server> creating = List.copyOf(this.plan.getToCreate().values());
    List<Plan.Update> attaching =
        this.plan.getToUpdate().values().stream().filter(Plan.Update::disksChanged).toList();

    if (creating.isEmpty() && attaching.isEmpty()) {
      log.debug("[ {} ] nothing to check (no VM to create, no disk to attach)", group);
      return preflight;
    }

    List<Server> servers = new ArrayList<>(creating);
    attaching.forEach(u -> servers.add(u.server()));

    ResourceGroups groups = groupResourcesAndCheckTemplates(preflight, servers, creating);
    Map<String, String> poolPaths = new LinkedHashMap<>();
    Set<String> availablePools = new LinkedHashSet<>();
    checkPools(preflight, groups.byPool(), poolPaths, availablePools);
    checkBaseImages(preflight, groups.byImage(), availablePools);
    checkNetworks(preflight, groups.byNetwork());

    preflight.checkVolumeCollisions(servers, poolPaths);
    for (Server s : creating) preflight.checkVolumeOwnership(s, this.actual, poolPaths, null);
    for (Plan.Update u : attaching)
      preflight.checkVolumeOwnership(u.server(), this.actual, poolPaths, u.actual().name());

    log.debug("[ {} ] preflight found {} problem(s)", group, preflight.getProblems().size());
    return preflight;
  }

  private record ResourceGroups(
      Map<String, List<Server>> byPool,
      Map<String, List<Server>> byImage,
      Map<String, List<Server>> byNetwork) {}

  private static ResourceGroups groupResourcesAndCheckTemplates(
      Preflight preflight, List<Server> servers, List<Server> creating) {
    // Grouped by the value first, so a pool, an image or a network shared by twenty VMs is looked
    // up once and reported once, against all the servers that need it.
    Map<String, List<Server>> byPool = new LinkedHashMap<>();
    Map<String, List<Server>> byImage = new LinkedHashMap<>();
    Map<String, List<Server>> byNetwork = new LinkedHashMap<>();

    for (Server s : servers) {
      byPool.computeIfAbsent(s.getPool(), k -> new ArrayList<>()).add(s);
      for (ExtraDisk d : s.getExtraDisks())
        byPool.computeIfAbsent(d.getPool(), k -> new ArrayList<>()).add(s);
    }
    for (Server s : creating) {
      byImage
          .computeIfAbsent(s.getPool() + "\u001f" + s.getVolLookup(), k -> new ArrayList<>())
          .add(s);
      byNetwork.computeIfAbsent(s.getNetwork(), k -> new ArrayList<>()).add(s);
      preflight.checkTemplates(s);
    }
    return new ResourceGroups(byPool, byImage, byNetwork);
  }

  private void checkPools(
      Preflight preflight,
      Map<String, List<Server>> byPool,
      Map<String, String> poolPaths,
      Set<String> availablePools) {
    byPool.forEach(
        (pool, needed) -> {
          PoolCheck check = storageOps.checkPool(pool);
          if (check.problem().isPresent()) {
            preflight.add(check.problem().get(), ids(needed));
          } else {
            availablePools.add(pool);
          }
          if (check.targetPath() != null) poolPaths.put(pool, check.targetPath());
        });
  }

  private void checkBaseImages(
      Preflight preflight, Map<String, List<Server>> byImage, Set<String> availablePools) {
    for (List<Server> needed : byImage.values()) {
      Server first = needed.get(0);
      if (availablePools.contains(first.getPool())) {
        storageOps
            .checkBaseImage(first.getPool(), first.getVolLookup())
            .ifPresent(p -> preflight.add(p, ids(needed)));
      }
    }
  }

  private void checkNetworks(Preflight preflight, Map<String, List<Server>> byNetwork) {
    for (List<Server> needed : byNetwork.values()) {
      networkOps
          .checkNetwork(needed.get(0).getNetwork())
          .ifPresent(p -> preflight.add(p, ids(needed)));
    }
  }

  Preflight joinPreflight() {
    Preflight preflight = new Preflight();
    if (this.plan == null) return preflight;
    this.plan
        .getReserved()
        .forEach(
            (id, r) -> {
              if (this.plan.getUnmanaged().contains(r.name())) preflight.add(r.problem(), id);
            });
    return preflight;
  }

  private void checkRenames(Preflight preflight) {
    for (Plan.Update u : plan.getToUpdate().values()) {
      if (!u.nameChanged()) continue;
      String target = u.server().getName();
      String id = u.server().getId();
      String field = "name of '" + id + "'";
      if (u.growChanged()) preflight.add(new Preflight.Problem(field, RENAME_WITH_DISK_GROWTH), id);
      if (actual.stream().anyMatch(d -> target.equals(d.name())))
        preflight.add(
            new Preflight.Problem(field, "'" + target + "' is already in use - choose a free name"),
            id);
      for (ExtraDisk disk : u.server().getExtraDisks()) {
        var original = u.actual().diskFor(disk, u.actual().name());
        if (!original.equals(u.actual().diskFor(disk, target)))
          preflight.add(
              new Preflight.Problem(
                  field, "set disk serial '" + disk.getName() + "' before renaming"),
              id);
      }
    }
  }

  /** A managed VM whose initialization cannot be told stops the run; nothing is guessed. */
  private void refuseUnknownInit(Preflight preflight) {
    this.plan
        .getUnknownInit()
        .forEach(
            (id, reason) ->
                preflight.add(
                    new Preflight.Problem(
                        "domain '" + id + "'",
                        reason + " - fix it with 'virsh metadata' or remove the domain by hand"),
                    id));
  }

  /**
   * Turns every disk the inventory wants smaller into a preflight problem, which stops the run.
   *
   * <p>It goes through preflight rather than through a mechanism of its own because preflight is
   * already what halts a run, and because the operator then reads one list of reasons instead of
   * two. It is added before preflight's early return: a group with nothing to create and no disk to
   * attach still has to stop if one of its disks is over size.
   *
   * <p>Costs nothing over the wire. The sizes were read when the snapshot was taken, and the
   * comparison was done by the plan.
   */
  private void refuseShrinks(Preflight preflight) {
    this.plan
        .getShrinks()
        .forEach(
            (id, disks) ->
                disks.forEach(
                    d ->
                        preflight.add(
                            new Preflight.Problem(
                                d.label() + " of '" + id + "'",
                                String.format(
                                    "%dG on the host, %dG in the inventory; a disk is never shrunk"
                                        + " - put %dG back in the inventory",
                                    d.actualGiB(), d.wantedGiB(), d.actualGiB())),
                            id)));
  }

  private static List<String> ids(List<Server> servers) {
    return servers.stream().map(Server::getId).toList();
  }
}
