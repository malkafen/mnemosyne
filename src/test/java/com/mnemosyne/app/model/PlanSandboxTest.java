package com.mnemosyne.app.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("Plan, sandbox VMs")
public class PlanSandboxTest {

  private static final String IMAGES = "/var/lib/libvirt/images/";
  private static final String SB = "sb-0123456789abcdef0123456789abcdef";

  private static Server server(String id) {
    Server s = new Server();
    s.setId(id);
    s.setCpu(2);
    s.setRam(2048);
    return s;
  }

  private static Server server(String id, String name) {
    Server s = server(id);
    s.setName(name);
    return s;
  }

  private static Map<String, Server> inventory(Server... servers) {
    Map<String, Server> m = new LinkedHashMap<>();
    for (Server s : servers) m.put(s.getId(), s);
    return m;
  }

  private static DomainState sandbox(String name, DomainState.Disk... disks) {
    return new DomainState(
        name, 2, 2048, null, null, Sandbox.MANAGED_BY, List.of(disks), true, false);
  }

  private static DomainState managed(String id, String name, int cpu, DomainState.Disk... disks) {
    return new DomainState(name, cpu, 2048, id, "1", "mnemosyne", List.of(disks), true, false);
  }

  private static DomainState.Disk disk(String target, String volName) {
    return new DomainState.Disk(target, IMAGES + volName, null);
  }

  private static Preflight preflightOf(Plan plan) {
    Preflight p = new Preflight();
    plan.getReserved().forEach((id, r) -> p.add(r.problem(), id));
    return p;
  }

  private static String print(Plan plan, boolean join, Preflight preflight) {
    PrintStream original = System.out;
    ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    try {
      System.setOut(new PrintStream(buffer, true, StandardCharsets.UTF_8));
      plan.print("hv01", join, preflight);
    } finally {
      System.setOut(original);
    }
    return buffer.toString(StandardCharsets.UTF_8);
  }

  @Test
  void sandboxMetadata_isNeitherManagedNorDeleted() {
    Plan plan = new Plan(List.of(sandbox(SB)), Map.of(), false, true);
    assertThat(sandbox(SB).managed()).isFalse();
    assertThat(sandbox(SB).sandbox()).isTrue();
    assertThat(plan.getToDelete()).isEmpty();
    assertThat(plan.getUnmanaged()).containsExactly(SB);
    assertThat(plan.getReserved()).isEmpty();
  }

  @Test
  void reservedName_isNotCreated_andBlocksWithTheReason() {
    Plan plan = new Plan(List.of(), inventory(server("lab", SB)), false);
    assertThat(plan.getToCreate()).isEmpty();
    assertThat(plan.getReserved()).containsOnlyKeys("lab");
    assertThat(print(plan, false, preflightOf(plan)))
        .contains("blocked: 1")
        .contains(
            "! lab  (name '"
                + SB
                + "' is reserved for sandbox VMs (sb-<32 hex>) - choose another name)")
        .doesNotContain("create");
  }

  @Test
  void nameHeldBySandboxVm_isNotAdopted_evenWithAnOrdinaryName() {
    Plan plan = new Plan(List.of(sandbox("lab-01")), inventory(server("lab-01")), false);
    assertThat(plan.getToAdopt()).isEmpty();
    assertThat(plan.getToCreate()).isEmpty();
    assertThat(plan.getReserved().get("lab-01").problem().reason())
        .isEqualTo("is held by a sandbox VM - choose another name");
  }

  @Test
  void reservedName_onAnUnmanagedDomain_isNotAdopted_andJoinPrintsItBlocked() {
    DomainState bare = new DomainState(SB, 2, 2048, null, null, null, List.of(), true, false);
    Plan plan = new Plan(List.of(bare, sandbox("other")), inventory(server(SB)), false);
    String out = print(plan, true, preflightOf(plan));
    assertThat(plan.getToAdopt()).isEmpty();
    assertThat(out)
        .contains("blocked: 1")
        .contains("unmanaged: 1")
        .contains("! " + SB + "  (name '" + SB + "' is reserved")
        .contains("> other")
        .doesNotContain("adopt");
  }

  @Test
  void managedVmAlreadyCarryingAReservedName_isStillUpdated() {
    Plan plan = new Plan(List.of(managed(SB, SB, 1)), inventory(server(SB)), false);
    assertThat(plan.getReserved()).isEmpty();
    assertThat(plan.getToUpdate()).containsOnlyKeys(SB);
  }

  @Test
  void renameIntoAReservedName_isRefused() {
    Plan plan = new Plan(List.of(managed("web", "web", 1)), inventory(server("web", SB)), false);
    assertThat(plan.getToUpdate()).isEmpty();
    assertThat(plan.getReserved().get("web").name()).isEqualTo(SB);
    assertThat(print(plan, false, preflightOf(plan))).contains("! web  (name '" + SB + "'");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "sb-0123456789abcdef0123456789abcde",
        "sb-0123456789abcdef0123456789abcdef0",
        "sb-0123456789ABCDEF0123456789ABCDEF",
        "sb-0123456789abcdef0123456789abcdeg",
        "xsb-0123456789abcdef0123456789abcdef",
        "sb-web"
      })
  void nearMisses_areOrdinaryNames(String name) {
    Plan plan = new Plan(List.of(), inventory(server(name)), false);
    assertThat(plan.getReserved()).isEmpty();
    assertThat(plan.getToCreate()).containsOnlyKeys(name);
  }

  @Test
  void rejectsSandboxBaseImagesOnlyForNewDomains() {
    Server web = server("web");
    web.setVolLookup(SB + ".qcow2");
    Plan create = new Plan(List.of(), inventory(web), false);
    assertThat(create.getToCreate()).isEmpty();
    assertThat(print(create, false, preflightOf(create)))
        .contains("blocked: 1", "volLookup", "choose another base image");
    Plan update = new Plan(List.of(managed("web", "web", 1)), inventory(web), false);
    assertThat(update.getReserved()).isEmpty();
    assertThat(update.getToUpdate()).containsKey("web");
  }

  @Test
  void joinRefusesAnOrdinaryDomainWithASandboxDisk() {
    DomainState bare =
        new DomainState(
            "web", 2, 2048, null, null, null, List.of(disk("vdb", SB + "-seed.iso")), false, false);
    Plan plan = new Plan(List.of(bare), inventory(server("web")), false);
    assertThat(plan.getToAdopt()).isEmpty();
    assertThat(print(plan, true, preflightOf(plan)))
        .contains("blocked: 1", "cannot adopt a domain with a sandbox disk");
  }

  @Test
  void growthProtectsUnownedOrSharedDisksButPreservesLegacyOwnedRoots() {
    var root = disk("vda", SB + ".qcow2").withCapacity(10);
    var inv = inventory(server(SB));
    Plan foreign = new Plan(List.of(managed(SB, SB, 2, root)), inv, false);
    assertThat(foreign.getToUpdate()).isEmpty();
    assertThat(print(foreign, false, preflightOf(foreign)))
        .contains("blocked: 1", "cannot grow a sandbox disk");
    var legacy = managed(SB, SB, 2, root.markOwned());
    Plan owned = new Plan(List.of(legacy), inv, false);
    assertThat(owned.getToUpdate().get(SB).toGrow()).hasSize(1);
    Plan shared = new Plan(List.of(legacy, sandbox("lab", root)), inv, false);
    assertThat(shared.getToUpdate()).isEmpty();
    assertThat(shared.getReserved()).containsOnlyKeys(SB);
  }

  @Test
  void ordinaryAdoption_andCreation_areUnchanged() {
    DomainState legacy =
        new DomainState("legacy", 2, 2048, null, null, null, List.of(), true, false);
    Plan plan =
        new Plan(List.of(legacy, sandbox(SB)), inventory(server("legacy"), server("web")), false);
    assertThat(plan.getToAdopt()).containsOnlyKeys("legacy");
    assertThat(plan.getToCreate()).containsOnlyKeys("web");
    assertThat(plan.getReserved()).isEmpty();
  }

  @Test
  void purgeDisks_keepsSandboxVolumes_butDeletesTheRest() {
    DomainState old =
        managed(
            "old",
            "old",
            2,
            disk("vda", "old.qcow2").markOwned(),
            disk("vdb", SB + ".qcow2"),
            disk("vdc", SB + "-seed.iso"),
            disk("vdd", "by-hand.qcow2"));
    Plan plan = new Plan(List.of(old), Map.of(), false, true);
    assertThat(plan.getToDelete().get("old"))
        .containsExactly(IMAGES + "old.qcow2", IMAGES + "by-hand.qcow2");
    assertThat(plan.getKept().get("old"))
        .containsExactly(
            IMAGES + SB + ".qcow2 - sandbox volume, left as is",
            IMAGES + SB + "-seed.iso - sandbox volume, left as is");
  }

  @Test
  void aVolumeASandboxVmUses_isKept_withOrWithoutPurge() {
    DomainState old = managed("old", "old", 2, disk("vda", "shared.qcow2").markOwned());
    DomainState lab = sandbox(SB, disk("vda", "shared.qcow2"));
    for (boolean purge : new boolean[] {false, true}) {
      Plan plan = new Plan(List.of(old, lab), Map.of(), false, purge);
      assertThat(plan.getToDelete()).containsOnlyKeys("old");
      assertThat(plan.getToDelete().get("old")).isEmpty();
      assertThat(plan.getKept().get("old"))
          .containsExactly(IMAGES + "shared.qcow2 - also attached to '" + SB + "', left as is");
    }
  }
}
