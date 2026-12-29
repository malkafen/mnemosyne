package com.mnemosyne.app.model;

import static com.mnemosyne.app.testutil.TestData.runningDomain;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;

import com.mnemosyne.app.model.DomainState.Disk;
import com.mnemosyne.app.model.Plan.DiskAttach;
import com.mnemosyne.app.model.Plan.DiskGrow;
import com.mnemosyne.app.model.Plan.DiskShrink;
import com.mnemosyne.app.model.Plan.Reservation;
import com.mnemosyne.app.model.Plan.Update;
import com.mnemosyne.app.model.Preflight.Problem;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PlanCombinationTest {
  private static final String SB = "sb-0123456789abcdef0123456789abcdef";
  private static final InitMarker PENDING = new InitMarker("pending", null, null, null);
  private static final InitMarker FINISHED = new InitMarker("finished", null, null, null);
  private static final InitMarker UNKNOWN = new InitMarker("other", null, null, null);

  private static ExtraDisk extra(String name, int size) {
    ExtraDisk disk = new ExtraDisk();
    disk.setName(name);
    disk.setSize(size);
    disk.setPool("default");
    return disk;
  }

  private static Server server(String id, ExtraDisk... extras) {
    Server server = new Server();
    server.setId(id);
    server.setCpu(2);
    server.setRam(2048);
    server.setDisk(30);
    server.setExtraDisks(List.of(extras));
    return server;
  }

  private static DomainState managed(String id, InitMarker init, Disk... disks) {
    return runningDomain(id, 2, 2048, disks).metadata(id, "1", "mnemosyne").init(init).build();
  }

  private static DomainState unmanaged(String name, String owner, Disk... disks) {
    return runningDomain(name, 2, 2048, disks).metadata(null, null, owner).build();
  }

  private static DomainState drift(String id, InitMarker init, String dataPath) {
    return managed(
            id,
            init,
            new Disk("vda", "/img/" + id + ".qcow2", null, 40),
            new Disk("vdb", dataPath, "data", 10),
            new Disk("vdc", "/img/" + id + "-scratch.raw", null))
        .withRuntime(false, false);
  }

  @Test
  void pendingUnknownAndReservedDomainsWithTheSameDrift() {
    DomainState pending = drift("web-01", PENDING, "/img/web-01-data.qcow2");
    DomainState unknown = drift("web-02", UNKNOWN, "/img/web-02-data.qcow2");
    DomainState reserved = drift("web-03", FINISHED, "/img/" + SB + ".qcow2");
    ExtraDisk logs = extra("logs", 50);
    Server web = server("web-02", extra("data", 20), logs);
    Map<String, Server> servers =
        Map.of(
            "web-01", server("web-01", extra("data", 20), extra("logs", 50)),
            "web-02", web,
            "web-03", server("web-03", extra("data", 20), extra("logs", 50)));

    Plan plan = new Plan(List.of(reserved, pending, unknown), servers, false);

    List<DiskShrink> shrinks = List.of(new DiskShrink("root disk", 40, 30));
    List<String> notes =
        List.of("disk 'vdc' (web-02-scratch.raw) is not in the inventory - left as is");
    Update update =
        new Update(
            web,
            unknown,
            List.of(new DiskAttach(logs, "vdd")),
            List.of(new DiskGrow("disk 'data'", "vdb", "/img/web-02-data.qcow2", 10, 20)),
            shrinks,
            notes);
    assertInitializationAndReservation(plan, pending);
    assertThat(plan.getNotes())
        .containsExactly(
            entry("web-02", notes),
            entry(
                "web-03",
                List.of("disk 'vdc' (web-03-scratch.raw) is not in the inventory - left as is")));
    assertThat(plan.getShrinks())
        .containsExactly(entry("web-02", shrinks), entry("web-03", shrinks));
    assertThat(plan.getToUpdate()).containsExactly(entry("web-02", update));
    assertThat(plan.getToUpdate().get("web-02").diff())
        .isEqualTo("power off->on, attach 'logs' 50G as vdd, grow disk 'data' 10G->20G");
    assertThat(plan.getToCreate()).isEmpty();
    assertThat(plan.getToAdopt()).isEmpty();
    assertThat(plan.getToDelete()).isEmpty();
    assertThat(plan.getKept()).isEmpty();
    assertThat(plan.getUnmanaged()).isEmpty();
  }

  private static void assertInitializationAndReservation(Plan plan, DomainState pending) {
    assertThat(plan.getPendingInit()).containsExactly(entry("web-01", pending));
    assertThat(plan.getUnknownInit())
        .containsExactly(entry("web-02", "has an unknown init state 'other' in <mnem:init>"));
    assertThat(plan.getReserved())
        .containsExactly(
            entry(
                "web-03",
                new Reservation(
                    "web-03",
                    new Problem(
                        "volume '/img/" + SB + ".qcow2'",
                        "cannot grow a sandbox disk - check the attachment"))));
  }

  @Test
  void reservedRenameStillReportsNotesAndShrinksInInventoryOrder() {
    Server web = server("web-01", extra("logs", 20), extra("data", 10));
    web.setName(SB);
    DomainState domain =
        managed(
            "web-01",
            FINISHED,
            new Disk("vda", "/img/root.qcow2", null, 60),
            new Disk("vdb", "/img/data.qcow2", "data", 15),
            new Disk("vdc", "/img/logs.qcow2", "logs", 25),
            new Disk("vdd", "/img/manual.raw", null));

    Plan plan = new Plan(List.of(domain), Map.of("web-01", web), false);

    Problem problem =
        new Problem(
            "name '" + SB + "'", "is reserved for sandbox VMs (sb-<32 hex>) - choose another name");
    assertThat(plan.getReserved()).containsExactly(entry("web-01", new Reservation(SB, problem)));
    assertThat(plan.getToUpdate()).isEmpty();
    assertThat(plan.getNotes())
        .containsExactly(
            entry(
                "web-01", List.of("disk 'vdd' (manual.raw) is not in the inventory - left as is")));
    assertThat(plan.getShrinks())
        .containsExactly(
            entry(
                "web-01",
                List.of(
                    new DiskShrink("root disk", 60, 30),
                    new DiskShrink("disk 'logs'", 25, 20),
                    new DiskShrink("disk 'data'", 15, 10))));
  }

  private static DomainState retiredPending() {
    return DomainState.builder("old-01", 2, 2048)
        .metadata("retired", "1", "mnemosyne")
        .disks(
            List.of(
                new Disk("vda", "/img/root.qcow2", null).markOwned(),
                new Disk("vdb", "/img/manual.raw", null),
                new Disk("vdc", "/img/data.qcow2", "data"),
                new Disk("vdd", "/img/" + SB + ".qcow2", null),
                new Disk("vde", "/img/managed.raw", null).markOwned(),
                new Disk("vdf", "/img/unmanaged.raw", null),
                new Disk("vdg", "/img/lab.raw", null).markOwned(),
                new Disk("vdh", "/legacy/" + SB + ".qcow2", null).markOwned()))
        .detachedOwned(List.of("/img/detached.raw"))
        .reusedPaths(List.of("/img/data.qcow2", "/img/reused.raw"))
        .init(PENDING)
        .build();
  }

  @ParameterizedTest
  @CsvSource({"false, false", "false, true", "true, false", "true, true"})
  void deletionFlagsForPendingDomainOutsideInventory(boolean deleteDisable, boolean purgeDisks) {
    var actual =
        List.of(
            retiredPending(),
            managed("web-01", FINISHED, new Disk("vda", "/img/managed.raw", null)),
            unmanaged("legacy", null, new Disk("vda", "/img/unmanaged.raw", null)),
            unmanaged("lab", Sandbox.MANAGED_BY, new Disk("vda", "/img/lab.raw", null)));

    Plan plan = new Plan(actual, Map.of("web-01", server("web-01")), deleteDisable, purgeDisks);

    assertThat(plan.getPendingInit()).isEmpty();
    assertThat(plan.getUnknownInit()).isEmpty();
    assertThat(plan.getReserved()).isEmpty();
    assertThat(plan.getToCreate()).isEmpty();
    assertThat(plan.getToAdopt()).isEmpty();
    assertThat(plan.getToUpdate()).isEmpty();
    assertThat(plan.getNotes()).isEmpty();
    assertThat(plan.getShrinks()).isEmpty();
    assertThat(plan.getUnmanaged()).containsExactly("lab", "legacy");
    if (deleteDisable) {
      assertThat(plan.getToDelete()).isEmpty();
      assertThat(plan.getKept()).isEmpty();
      return;
    }

    String legacy = "/legacy/" + SB + ".qcow2";
    List<String> deleted =
        purgeDisks
            ? List.of("/img/root.qcow2", "/img/manual.raw", "/img/data.qcow2", legacy)
            : List.of("/img/root.qcow2", legacy);
    List<String> kept = new ArrayList<>();
    if (!purgeDisks) {
      kept.add("/img/manual.raw - not created by mnemosyne, left as is (--purge-disks deletes it)");
      kept.add(
          "/img/data.qcow2 - found in the pool and reused by mnemosyne, not created by it, left as is (--purge-disks deletes it)");
    }
    kept.addAll(
        List.of(
            "/img/" + SB + ".qcow2 - sandbox volume, left as is",
            "/img/managed.raw - also attached to 'web-01', left as is",
            "/img/unmanaged.raw - also attached to 'legacy', left as is",
            "/img/lab.raw - also attached to 'lab', left as is",
            "/img/detached.raw - created by mnemosyne but no longer attached, left as is",
            "/img/reused.raw - reused by mnemosyne, no longer attached, left as is"));
    assertThat(plan.getToDelete()).containsExactly(entry("old-01", deleted));
    assertThat(plan.getKept()).containsExactly(entry("old-01", kept));
  }

  @Test
  void oneVolumeSharedWithManagedUnmanagedAndSandboxDomainsSurvivesPurge() {
    Disk shared = new Disk("vda", "/img/shared.raw", null);
    var actual =
        List.of(
            managed("old-01", FINISHED, shared.markOwned()),
            managed("web-01", FINISHED, shared),
            unmanaged("legacy", null, shared),
            unmanaged("lab", Sandbox.MANAGED_BY, shared));

    Plan plan = new Plan(actual, Map.of("web-01", server("web-01")), false, true);

    assertThat(plan.getToDelete()).containsExactly(entry("old-01", List.of()));
    assertThat(plan.getKept()).containsOnlyKeys("old-01");
    assertThat(plan.getKept().get("old-01"))
        .singleElement()
        .asString()
        .startsWith("/img/shared.raw - also attached to ");
  }

  @Test
  void unreadRootCapacityDoesNotHideAnExtraDiskGrow() {
    Server server = server("web-01", extra("data", 60));
    DomainState domain =
        managed(
            "web-01",
            FINISHED,
            new Disk("sda", "/img/root.qcow2", null),
            new Disk("sdc", "/img/archive.raw", "data", 20));

    Plan plan = new Plan(List.of(domain), Map.of("web-01", server), false);

    DiskGrow grow = new DiskGrow("disk 'data'", "sdc", "/img/archive.raw", 20, 60);
    assertThat(plan.getToUpdate())
        .containsExactly(
            entry(
                "web-01",
                new Update(server, domain, List.of(), List.of(grow), List.of(), List.of())));
    assertThat(plan.getShrinks()).isEmpty();
    assertThat(plan.getNotes()).isEmpty();
    assertThat(plan.getReserved()).isEmpty();
  }

  @Test
  void partialTargetAllocationKeepsInventoryOrderAndReportsOverflowBeforeUnknownDisks() {
    List<Disk> disks = new ArrayList<>();
    disks.add(new Disk("sda", "/img/root.qcow2", null));
    List<ExtraDisk> extras = new ArrayList<>();
    for (char c = 'd'; c <= 'w'; c++) {
      String name = "data-" + c;
      disks.add(new Disk("sd" + c, "/img/" + name + ".qcow2", name));
      extras.add(extra(name, 10));
    }
    disks.add(new Disk("sdx", "/img/first.raw", null));
    disks.add(new Disk("sdy", "/img/second.raw", null));
    disks.add(new Disk("sdz", "/img/third.raw", null));
    ExtraDisk logs = extra("logs", 10);
    ExtraDisk cache = extra("cache", 15);
    extras.addAll(List.of(logs, cache, extra("temp", 20), extra("backup", 40)));
    Server server = server("web-01");
    server.setExtraDisks(extras);
    DomainState domain = managed("web-01", FINISHED).withDisks(disks);

    Plan plan = new Plan(List.of(domain), Map.of("web-01", server), false);

    List<String> notes =
        List.of(
            "disk 'temp': no free target device name on this domain - not attached",
            "disk 'backup': no free target device name on this domain - not attached",
            "disk 'sdx' (first.raw) is not in the inventory - left as is",
            "disk 'sdy' (second.raw) is not in the inventory - left as is",
            "disk 'sdz' (third.raw) is not in the inventory - left as is");
    var attach = List.of(new DiskAttach(logs, "sdb"), new DiskAttach(cache, "sdc"));
    assertThat(plan.getToUpdate())
        .containsExactly(
            entry("web-01", new Update(server, domain, attach, List.of(), List.of(), notes)));
    assertThat(plan.getNotes()).containsExactly(entry("web-01", notes));
    assertThat(plan.getShrinks()).isEmpty();
  }

  @Test
  void shufflingDomainsAndInventoryPreservesAllEntriesAndBothReports() {
    List<DomainState> domains = new ArrayList<>();
    List<Server> servers = new ArrayList<>();
    for (String suffix : List.of("-02", "-01")) {
      domains.add(drift("web" + suffix, UNKNOWN, "/img/web" + suffix + "-data.qcow2"));
      domains.add(managed("init" + suffix, PENDING));
      domains.add(
          managed(
              "old" + suffix,
              FINISHED,
              new Disk("vda", "/img/old" + suffix + ".qcow2", null).markOwned(),
              new Disk("vdb", "/img/manual" + suffix + ".raw", null)));
      domains.add(unmanaged("legacy" + suffix, null));
      domains.add(unmanaged("lab" + suffix, Sandbox.MANAGED_BY));
      servers.add(server("web" + suffix, extra("data", 20), extra("logs", 50)));
      servers.add(server("init" + suffix));
      servers.add(server("new" + suffix));
      servers.add(server("legacy" + suffix));
      servers.add(server("lab" + suffix));
    }

    Plan expected = new Plan(domains, inventory(servers), false);
    String expectedReport = report(expected, false);
    String expectedJoin = report(expected, true);
    Random random = new Random(42);
    for (int i = 0; i < 10; i++) {
      Collections.shuffle(domains, random);
      Collections.shuffle(servers, random);
      Plan actual = new Plan(domains, inventory(servers), false);
      assertSameEntriesInOrder(expected, actual);
      assertThat(report(actual, false)).isEqualTo(expectedReport);
      assertThat(report(actual, true)).isEqualTo(expectedJoin);
    }
  }

  private static Map<String, Server> inventory(List<Server> servers) {
    Map<String, Server> inventory = new LinkedHashMap<>();
    for (Server server : servers) inventory.put(server.getId(), server);
    return inventory;
  }

  private static void assertSameEntriesInOrder(Plan expected, Plan actual) {
    assertThat(actual.getToCreate()).containsExactlyEntriesOf(expected.getToCreate());
    assertThat(actual.getToAdopt()).containsExactlyEntriesOf(expected.getToAdopt());
    assertThat(actual.getToUpdate()).containsExactlyEntriesOf(expected.getToUpdate());
    assertThat(actual.getToDelete()).containsExactlyEntriesOf(expected.getToDelete());
    assertThat(actual.getKept()).containsExactlyEntriesOf(expected.getKept());
    assertThat(actual.getUnmanaged()).containsExactlyElementsOf(expected.getUnmanaged());
    assertThat(actual.getPendingInit()).containsExactlyEntriesOf(expected.getPendingInit());
    assertThat(actual.getUnknownInit()).containsExactlyEntriesOf(expected.getUnknownInit());
    assertThat(actual.getReserved()).containsExactlyEntriesOf(expected.getReserved());
    assertThat(actual.getNotes()).containsExactlyEntriesOf(expected.getNotes());
    assertThat(actual.getShrinks()).containsExactlyEntriesOf(expected.getShrinks());
  }

  private static String report(Plan plan, boolean join) {
    Preflight preflight = new Preflight();
    plan.getReserved().forEach((id, reservation) -> preflight.add(reservation.problem(), id));
    if (!join) {
      plan.getUnknownInit()
          .forEach((id, reason) -> preflight.add(new Problem("domain '" + id + "'", reason), id));
    }
    return PlanReportTest.print(plan, join, preflight);
  }
}
