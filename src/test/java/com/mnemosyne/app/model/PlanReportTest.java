package com.mnemosyne.app.model;

import static com.mnemosyne.app.testutil.TestData.runningDomain;
import static org.assertj.core.api.Assertions.assertThat;

import com.mnemosyne.app.model.DomainState.Disk;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PlanReportTest {
  private static final String SANDBOX = "sb-0123456789abcdef0123456789abcdef";

  static String print(Plan plan, boolean join, Preflight preflight) {
    PrintStream original = System.out;
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    try {
      System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
      plan.print("hv-01", join, preflight);
    } finally {
      System.setOut(original);
    }
    return buffer.toString(StandardCharsets.UTF_8);
  }

  private static Server server(String id, String name) {
    Server server = new Server();
    server.setId(id);
    server.setName(name);
    server.setCpu(2);
    server.setRam(2048);
    server.setDisk(30);
    return server;
  }

  private static ExtraDisk extra(String name, int size, String pool) {
    ExtraDisk disk = new ExtraDisk();
    disk.setName(name);
    disk.setSize(size);
    disk.setPool(pool);
    return disk;
  }

  private static DomainState managed(String id, Disk... disks) {
    return runningDomain(id, 2, 2048, disks).metadata(id, "1", "mnemosyne").build();
  }

  private static DomainState unmanaged(String name, Disk... disks) {
    return runningDomain(name, 2, 2048, disks).build();
  }

  private static DomainState initializing(String id, InitMarker marker) {
    return runningDomain(id, 2, 2048).metadata(id, "1", "mnemosyne").init(marker).build();
  }

  private static DomainState withNote(String id) {
    return managed(
        id,
        new Disk("vda", "/img/" + id + ".qcow2", null),
        new Disk("vdb", "/img/" + id + "-scratch.raw", null));
  }

  private static DomainState retired() {
    return DomainState.builder("old-01", 2, 2048)
        .metadata("retired", "1", "mnemosyne")
        .disks(
            List.of(
                new Disk("vda", "/img/root.qcow2", null).markOwned(),
                new Disk("vdb", "/img/manual.raw", null),
                new Disk("vdc", "/img/shared.raw", null).markOwned(),
                new Disk("vdd", "/img/data.qcow2", "data")))
        .detachedOwned(List.of("/img/cache.raw"))
        .reusedPaths(List.of("/img/data.qcow2", "/img/archive.raw"))
        .build();
  }

  private static List<DomainState> domains() {
    return List.of(
        retired(),
        managed("old-02"),
        managed("old-03", new Disk("vda", "/img/kept.raw", null)),
        managed(
            "web-04",
            new Disk("vda", "/img/web-04.qcow2", null, 20),
            new Disk("vdb", "/img/web-04-data.qcow2", "data", 10)),
        managed("web-02"),
        withNote("web-01"),
        withNote("web-03"),
        initializing("init-02", new InitMarker("pending", null, null, null)),
        initializing("init-01", new InitMarker("pending", null, "2026-09-25T10:00:00Z", null)),
        initializing("init-03", null),
        unmanaged("legacy-01", new Disk("vda", "/img/shared.raw", null)),
        withNote("disk-02"),
        withNote("disk-01"),
        managed("db-01", new Disk("vda", "/img/db-01.qcow2", null, 40)));
  }

  private static Map<String, Server> inventory() {
    Map<String, Server> servers = new LinkedHashMap<>();
    for (String id :
        List.of("init-01", "init-02", "init-03", "disk-01", "disk-02", "db-01", "new-02", "web-03"))
      servers.put(id, server(id, id));
    Server restart = server("web-01", "front-01");
    restart.setCpu(4);
    restart.setRam(4096);
    restart.setAutostart(true);
    servers.put("web-01", restart);
    Server stop = server("web-02", "front-02");
    stop.setLaunch(false);
    servers.put("web-02", stop);
    servers.get("web-03").setExtraDisks(List.of(extra("archive", 40, "cold")));
    Server grow = server("web-04", "web-04");
    grow.setExtraDisks(List.of(extra("data", 40, "default"), extra("logs", 20, "fast")));
    servers.put("web-04", grow);
    servers.get("new-02").setPool("cold");
    servers.get("new-02").setNetwork("private");
    servers.put("join-01", server("join-01", "legacy-01"));
    Server create = server("new-01", "worker-01");
    create.setLaunch(false);
    create.setExtraDisks(List.of(extra("logs", 20, "fast"), extra("data", 50, "default")));
    servers.put("new-01", create);
    servers.put("lab-01", server("lab-01", SANDBOX));
    return servers;
  }

  @Test
  void allSectionsAndBlockersAppearOnceInPlanOrder() {
    Plan plan = new Plan(domains(), inventory(), false);
    Preflight preflight = new Preflight();
    preflight.add(new Preflight.Problem("pool 'cold'", "missing"), List.of("web-03", "new-02"));
    preflight.add(new Preflight.Problem("network 'private'", "inactive"), "new-02");
    preflight.add(new Preflight.Problem("disk 'vdb'", "already in use"), "disk-02");
    preflight.add(new Preflight.Problem("root disk of 'db-01'", "cannot shrink"), "db-01");
    plan.getUnknownInit()
        .forEach(
            (id, reason) ->
                preflight.add(new Preflight.Problem("domain '" + id + "'", reason), id));
    plan.getReserved().forEach((id, reservation) -> preflight.add(reservation.problem(), id));

    assertThat(print(plan, false, preflight))
        .isEqualTo(
            """
            [ hv-01 ]  delete: 3, update: 3, blocked: 6, pending: 2, unjoined: 1, create: 1, note: 1
              - old-01
                  /img/root.qcow2
                  /img/manual.raw - not created by mnemosyne, left as is (--purge-disks deletes it)
                  /img/shared.raw - also attached to 'legacy-01', left as is
                  /img/data.qcow2 - found in the pool and reused by mnemosyne, not created by it, left as is (--purge-disks deletes it)
                  /img/cache.raw - created by mnemosyne but no longer attached, left as is
                  /img/archive.raw - reused by mnemosyne, no longer attached, left as is
              - old-02  (no disks)
              - old-03
                  /img/kept.raw - not created by mnemosyne, left as is (--purge-disks deletes it)
              ~ web-01  (name web-01->front-01, cpu 2->4, ram 2048->4096, autostart false->true)
                  WARNING: Renaming will shut down this VM (rename stops if still running after 60s). It will restart under the new name.
                  disk 'vdb' (web-01-scratch.raw) is not in the inventory - left as is
              ~ web-02  (name web-02->front-02, power on->off)
                  WARNING: Renaming will shut down this VM (rename stops if still running after 60s). It will remain off.
              ! web-03  (pool 'cold' missing)
              ~ web-04  (attach 'logs' 20G as vdc, grow root disk 20G->30G, grow disk 'data' 10G->40G)
              ! init-01  (init pending since 2026-09-25T10:00:00Z: cloud-init never confirmed it finished - left as is)
              ! init-02  (init pending: cloud-init never confirmed it finished - left as is)
              ! join-01  (name 'legacy-01' is taken by an unmanaged domain - adopt it with --join)
              + new-01  (off after init)
                  worker-01-logs.qcow2 20G in pool 'fast'
                  worker-01-data.qcow2 50G in pool 'default'
              ! new-02  (pool 'cold' missing; network 'private' inactive)
              i disk-01
                  disk 'vdb' (disk-01-scratch.raw) is not in the inventory - left as is
              ! disk-02  (disk 'vdb' already in use)
              ! db-01  (root disk of 'db-01' cannot shrink)
              ! init-03  (domain 'init-03' has no <mnem:init>, so whether it was ever initialized cannot be told)
              ! lab-01  (name 'sb-0123456789abcdef0123456789abcdef' is reserved for sandbox VMs (sb-<32 hex>) - choose another name)

            """);
  }

  @Test
  void joinListsOnlyUnmanagedDomainsByNameAndUsesInventoryIdsForAdoptionAndBlockers() {
    Plan plan =
        new Plan(
            List.of(
                unmanaged(SANDBOX),
                managed("old-01"),
                unmanaged("legacy-01"),
                unmanaged("other-01")),
            Map.of(
                "join-01", server("join-01", "legacy-01"),
                "lab-01", server("lab-01", SANDBOX),
                "new-01", server("new-01", "new-01")),
            false);
    Preflight preflight = new Preflight();
    plan.getReserved().forEach((id, reservation) -> preflight.add(reservation.problem(), id));

    assertThat(print(plan, true, preflight))
        .isEqualTo(
            """
            [ hv-01 ]  adopt: 1, unmanaged: 1, blocked: 1
              + legacy-01  (as 'join-01')
              > other-01
              ! lab-01  (name 'sb-0123456789abcdef0123456789abcdef' is reserved for sandbox VMs (sb-<32 hex>) - choose another name)

            """);
  }

  @Test
  void emptyGroupHasADistinctSummaryForEachMode() {
    Plan plan = new Plan(List.of(), Map.of(), false);

    assertThat(print(plan, true, new Preflight()))
        .isEqualTo(
            """
            [ hv-01 ]  no unmanaged domains

            """);
    assertThat(print(plan, false, new Preflight()))
        .isEqualTo(
            """
            [ hv-01 ]  no changes

            """);
  }
}
