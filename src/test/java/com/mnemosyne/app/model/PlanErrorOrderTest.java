package com.mnemosyne.app.model;

import static com.mnemosyne.app.testutil.TestData.runningDomain;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.entry;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.mnemosyne.app.model.DomainState.Disk;
import com.mnemosyne.app.model.Preflight.Problem;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PlanErrorOrderTest {
  private static final String SB = "sb-0123456789abcdef0123456789abcdef";
  private static final String ROOT = SB + ".qcow2";
  private static final String SEED = SB + "-seed.iso";
  private static final String NAME_REASON =
      "is reserved for sandbox VMs (sb-<32 hex>) - choose another name";
  private static final String VOLUME_REASON =
      "is reserved for sandbox VMs - choose another server or disk name";

  private static Server server(String id, String name) {
    Server server = new Server();
    server.setId(id);
    server.setName(name);
    server.setCpu(2);
    server.setRam(2048);
    server.setDisk(30);
    return server;
  }

  private static DomainState managed(String id, String name, Disk... disks) {
    return runningDomain(name, 2, 2048, disks).metadata(id, "1", "mnemosyne").build();
  }

  private static DomainState holder(String name, String managedBy, Disk... disks) {
    return runningDomain(name, 2, 2048, disks).metadata(null, null, managedBy).build();
  }

  private static Map<String, Server> inventoryWithProbe(Server... servers) {
    Server probe = spy(server("probe", "probe"));
    doThrow(new AssertionError("Reservation evaluated before duplicate checks"))
        .when(probe)
        .getVolLookup();
    Map<String, Server> inventory = new LinkedHashMap<>();
    inventory.put(probe.getId(), probe);
    for (Server server : servers) inventory.put(server.getId(), server);
    return inventory;
  }

  @Test
  void firstRepeatedServerIdNamesBothDomainsInEncounterOrderBeforeReservations() {
    var domains =
        List.of(
            managed("api", "api-01"),
            managed("web", "web-02"),
            managed("web", "web-01"),
            managed("api", "api-02"),
            managed("web", "web-03"));
    var servers = inventoryWithProbe();

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Plan(domains, servers, true, true))
        .withMessage(
            "Duplicate serverId 'web' on domains 'web-02' and 'web-01' - resolve the conflicting metadata");
  }

  @Test
  void firstRepeatedServerNameWinsBeforeReservations() {
    var servers =
        inventoryWithProbe(
            server("api", "api-01"), server("web", "web-01"),
            server("web-01", null), server("api-02", "api-01"));

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Plan(List.of(), servers, false))
        .withMessage("Duplicate server name 'web-01' - choose a unique name");
  }

  @Test
  void duplicateServerIdWinsOverDuplicateInventoryName() {
    var domains = List.of(managed("db", "db-01"), managed("db", "db-02"));
    var servers = inventoryWithProbe(server("app", SB), server("web", SB));

    assertThatIllegalArgumentException()
        .isThrownBy(() -> new Plan(domains, servers, false))
        .withMessage(
            "Duplicate serverId 'db' on domains 'db-01' and 'db-02' - resolve the conflicting metadata");
  }

  private static void assertReservation(Server server, Problem expected, DomainState... domains) {
    Plan plan = new Plan(List.of(domains), Map.of(server.getId(), server), false);
    assertThat(plan.getReserved())
        .containsExactly(entry(server.getId(), new Plan.Reservation(server.getName(), expected)));
    assertThat(plan.getToCreate()).isEmpty();
    assertThat(plan.getToAdopt()).isEmpty();
    assertThat(plan.getToUpdate()).isEmpty();
  }

  @Test
  void reservedNameWinsOverSandboxHolderAdoptionDiskAndBaseImage() {
    Server web = server("web", SB);
    Problem name = new Problem("name '" + SB + "'", NAME_REASON);
    assertReservation(web, name, holder(SB, Sandbox.MANAGED_BY));
    assertReservation(web, name, holder(SB, null, new Disk("vda", "/img/" + ROOT, null)));

    web.setVolLookup(SEED);
    assertReservation(web, name);
  }

  @Test
  void sandboxHolderWinsOverItsDiskAndCreationChecks() {
    Server web = server("web", "web-01");
    web.setVolLookup(ROOT);
    assertReservation(
        web,
        new Problem("name 'web-01'", "is held by a sandbox VM - choose another name"),
        holder("web-01", Sandbox.MANAGED_BY, new Disk("vda", "/img/" + ROOT, null)));
  }

  @Test
  void adoptionReportsFirstReservedDiskBeforeCreationChecks() {
    Server web = server("web", "web-01");
    web.setVolLookup(ROOT);
    assertReservation(
        web,
        new Problem(
            "volume '" + SEED + "'",
            "cannot adopt a domain with a sandbox disk - check the attachment"),
        holder(
            "web-01",
            null,
            new Disk("vda", "/img/web-01.qcow2", null),
            new Disk("vdb", "/img/" + SEED, null),
            new Disk("vdc", "/img/" + ROOT, null)));
  }

  @Test
  void adoptionWithOrdinaryDisksIgnoresReservedCreationVolumes() {
    Server web = spy(server("web", "web-01"));
    web.setVolLookup(ROOT);
    doReturn(List.of(SEED)).when(web).extraVolNames();

    Plan plan =
        new Plan(
            List.of(holder("web-01", null, new Disk("vda", "/img/web-01.qcow2", null))),
            Map.of("web", web),
            false);

    assertThat(plan.getReserved()).isEmpty();
    assertThat(plan.getToAdopt()).containsExactly(entry("web", web));
    assertThat(plan.getToCreate()).isEmpty();
  }

  @Test
  void creationChecksLookupThenRootThenExtraVolumesInOrder() {
    // A real root volume derives its name from the VM, which would fail the name check first.
    Server web = spy(server("web", "web-01"));
    doReturn(List.of("data.qcow2", SEED, ROOT)).when(web).extraVolNames();
    assertReservation(web, new Problem("volume '" + SEED + "'", VOLUME_REASON));

    doReturn(ROOT).when(web).getVolName();
    assertReservation(web, new Problem("volume '" + ROOT + "'", VOLUME_REASON));

    web.setVolLookup(SEED);
    assertReservation(
        web,
        new Problem(
            "volLookup '" + SEED + "'", "is reserved for sandbox VMs - choose another base image"));
  }

  @Test
  void reservedRenameTakesPrecedenceOverSandboxDiskGrowth() {
    DomainState actual = managed("web", "web-01", new Disk("vda", "/img/" + ROOT, null, 10));
    Server web = server("web", "web-01");
    assertReservation(
        web,
        new Problem(
            "volume '/img/" + ROOT + "'", "cannot grow a sandbox disk - check the attachment"),
        actual);

    web.setName(SB);
    assertReservation(web, new Problem("name '" + SB + "'", NAME_REASON), actual);
  }
}
