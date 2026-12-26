package com.mnemosyne.app.model;

import com.mnemosyne.app.output.Report;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Prints the plan with its preflight results. */
final class PlanPrinter {

  private final Plan plan;

  PlanPrinter(Plan plan) {
    this.plan = plan;
  }

  void print(String group, boolean isJoin, Preflight preflight) {
    Report report = new Report();

    if (isJoin) {
      addJoinEntries(report, preflight);
      report.print(group, "no unmanaged domains");
      return;
    }

    addDeletions(report);
    addUpdates(report, preflight);
    addPendingInit(report);
    addUnjoined(report);
    addCreations(report, preflight);
    addNotes(report, preflight);
    addRemainingBlockers(report, preflight);

    report.print(group, "no changes");
  }

  private void addJoinEntries(Report report, Preflight preflight) {
    Map<String, String> adoptByName =
        plan.getToAdopt().entrySet().stream()
            .collect(Collectors.toMap(e -> e.getValue().getName(), Map.Entry::getKey));
    Map<String, String> reservedByName =
        plan.getReserved().entrySet().stream()
            .collect(Collectors.toMap(e -> e.getValue().name(), Map.Entry::getKey, (a, b) -> a));

    for (String n : plan.getUnmanaged()) {
      String id = adoptByName.get(n);
      String refused = reservedByName.get(n);
      if (id != null) report.add("adopt", "+", n, "as '" + id + "'");
      else if (refused == null || !blocked(report, preflight, refused))
        report.add("unmanaged", ">", n, "");
    }
  }

  private void addDeletions(Report report) {
    plan.getToDelete()
        .forEach(
            (n, disks) -> {
              report.add(
                  "delete",
                  "-",
                  n,
                  disks.isEmpty() && plan.getKept().get(n).isEmpty() ? "no disks" : "");
              report.sub(disks);
              report.sub(plan.getKept().get(n));
            });
  }

  private void addUpdates(Report report, Preflight preflight) {
    plan.getToUpdate()
        .forEach(
            (id, u) -> {
              if (blocked(report, preflight, id)) return;
              report.add("update", "~", id, u.diff());
              if (u.nameChanged() && u.actual().active())
                report.sub(
                    List.of(
                        "WARNING: Renaming will shut down this VM (rename stops if still running after 60s). "
                            + (u.server().isLaunch()
                                ? "It will restart under the new name."
                                : "It will remain off.")));
              report.sub(plan.getNotes().getOrDefault(id, List.of()));
            });
  }

  private void addPendingInit(Report report) {
    plan.getPendingInit()
        .forEach(
            (id, d) ->
                report.add(
                    "pending",
                    "!",
                    id,
                    "init pending"
                        + (d.init().created() == null ? "" : " since " + d.init().created())
                        + ": cloud-init never confirmed it finished - left as is"));
  }

  private void addUnjoined(Report report) {
    // An inventory server whose name an unmanaged domain already holds is neither created nor
    // updated, and a plan that said nothing about it would read as "no changes" while the
    // domain on the host is somebody else's.
    plan.getToAdopt()
        .forEach(
            (id, s) ->
                report.add(
                    "unjoined",
                    "!",
                    id,
                    "name '"
                        + s.getName()
                        + "' is taken by an unmanaged domain - adopt it with --join"));
  }

  private void addCreations(Report report, Preflight preflight) {
    plan.getToCreate()
        .forEach(
            (id, s) -> {
              if (blocked(report, preflight, id)) return;
              report.add("create", "+", id, s.isLaunch() ? "" : "off after init");
              report.sub(createDiskLines(s));
            });
  }

  private void addNotes(Report report, Preflight preflight) {
    // Servers with something to report but nothing to do. They are not a change, so they are
    // counted separately: an operator reading "update: 0, note: 1" knows nothing will be touched.
    plan.getNotes()
        .forEach(
            (id, lines) -> {
              if (plan.getToUpdate().containsKey(id)) return;
              if (blocked(report, preflight, id)) return;
              report.add("note", "i", id, "");
              report.sub(lines);
            });
  }

  private void addRemainingBlockers(Report report, Preflight preflight) {
    // A server whose only finding is a disk that must not shrink has neither work nor a note, and
    // would otherwise vanish from the plan that is about to stop because of it.
    // The same goes for a domain whose init state cannot be told and that has no drift either,
    // and for a server refused for claiming a sandbox name, which is in no other list.
    Stream.of(
            plan.getShrinks().keySet(), plan.getUnknownInit().keySet(), plan.getReserved().keySet())
        .flatMap(Set::stream)
        .distinct()
        .forEach(
            id -> {
              if (plan.getToUpdate().containsKey(id) || plan.getNotes().containsKey(id)) return;
              blocked(report, preflight, id);
            });
  }

  /** Prints an entry as blocked when preflight refused it, and reports whether it did. */
  private static boolean blocked(Report report, Preflight preflight, String id) {
    List<String> blockers = preflight.blockers(id);
    if (blockers.isEmpty()) return false;
    report.add("blocked", "!", id, String.join("; ", blockers));
    return true;
  }

  /** The disks a new VM is getting, listed under its entry the way deleted volumes are. */
  private static List<String> createDiskLines(Server s) {
    Map<String, String> lines = new LinkedHashMap<>();
    s.getExtraDisks()
        .forEach(
            d ->
                lines.put(
                    d.getName(),
                    String.format(
                        "%s %dG in pool '%s'", d.volName(s.getName()), d.getSize(), d.getPool())));
    return List.copyOf(lines.values());
  }
}
