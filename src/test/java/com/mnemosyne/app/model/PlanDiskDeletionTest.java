package com.mnemosyne.app.model;

import static com.mnemosyne.app.model.PlanDiskFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("Plan, disk deletion and retention")
class PlanDiskDeletionTest {
  @Test
  void deletingAVmTakesEveryOneOfItsVolumesWithIt_andThePlanListsThem() {
    DomainState d =
        DomainState.builder("old-db", 2, 2048)
            .metadata("old-db", "1", "mnemosyne")
            .disks(
                List.of(
                    new DomainState.Disk("vda", IMAGES + "old-db.qcow2", null).markOwned(),
                    new DomainState.Disk("vdb", IMAGES + "old-db-data.qcow2", "data").markOwned()))
            .build();
    Plan result = new Plan(List.of(d), Map.of(), false);
    assertThat(result.getToDelete().get("old-db"))
        .containsExactly(IMAGES + "old-db.qcow2", IMAGES + "old-db-data.qcow2");
  }

  @Test
  void deletingAVmLeavesVolumesItDidNotCreate_andOnesAnotherDomainUses() {
    DomainState d =
        DomainState.builder("old-db", 2, 2048)
            .metadata("old-db", "1", "mnemosyne")
            .disks(
                List.of(
                    new DomainState.Disk("vda", IMAGES + "old-db.qcow2", null).markOwned(),
                    new DomainState.Disk("vdb", IMAGES + "handmade.qcow2", null),
                    new DomainState.Disk("vdc", IMAGES + "shared.raw", null).markOwned()))
            .build();
    DomainState other =
        DomainState.builder("legacy", 1, 1024)
            .disks(List.of(new DomainState.Disk("vda", IMAGES + "shared.raw", null)))
            .build();
    Plan result = new Plan(List.of(d, other), Map.of(), false);
    assertThat(result.getToDelete().get("old-db")).containsExactly(IMAGES + "old-db.qcow2");
    assertThat(result.getKept().get("old-db"))
        .containsExactly(
            IMAGES
                + "handmade.qcow2"
                + " - not created by mnemosyne, left as is (--purge-disks deletes it)",
            IMAGES + "shared.raw - also attached to 'legacy', left as is");
  }

  @Test
  void aRecordedVolumeDetachedByHand_isListedUnderTheDelete_andKeptEvenWithPurge() {
    DomainState d =
        DomainState.builder("old-db", 2, 2048)
            .metadata("old-db", "1", "mnemosyne")
            .disks(List.of(new DomainState.Disk("vda", IMAGES + "old-db.qcow2", null).markOwned()))
            .detachedOwned(List.of(IMAGES + "old-db-cache.qcow2"))
            .build();
    Plan result = new Plan(List.of(d), Map.of(), false, true);
    assertThat(result.getToDelete().get("old-db")).containsExactly(IMAGES + "old-db.qcow2");
    assertThat(result.getKept().get("old-db"))
        .containsExactly(
            IMAGES
                + "old-db-cache.qcow2 - created by mnemosyne but no longer attached, left as is");
  }

  @Test
  void deletingAVmLeavesTheVolumesItReused_attachedOrNot_andSaysSo() {
    DomainState d =
        DomainState.builder("old-db", 2, 2048)
            .metadata("old-db", "1", "mnemosyne")
            .disks(
                List.of(
                    new DomainState.Disk("vda", IMAGES + "old-db.qcow2", null).markOwned(),
                    new DomainState.Disk("vdb", IMAGES + "old-db-data.qcow2", "data")))
            .reusedPaths(List.of(IMAGES + "old-db-data.qcow2", IMAGES + "old-db-cache.qcow2"))
            .build();
    Plan result = new Plan(List.of(d), Map.of(), false);
    assertThat(result.getToDelete().get("old-db")).containsExactly(IMAGES + "old-db.qcow2");
    assertThat(result.getKept().get("old-db"))
        .containsExactly(
            IMAGES
                + "old-db-data.qcow2 - found in the pool and reused by mnemosyne, not created by"
                + " it, left as is (--purge-disks deletes it)",
            IMAGES + "old-db-cache.qcow2 - reused by mnemosyne, no longer attached, left as is");
  }

  @Test
  void purgeDisks_takesEveryVolume_butStillNotOneAnotherDomainUses() {
    DomainState d =
        DomainState.builder("legacy-01", 1, 1024)
            .metadata("legacy-01", "1", "mnemosyne")
            .disks(
                List.of(
                    new DomainState.Disk("vda", IMAGES + "legacy-01-disk0.img", null),
                    new DomainState.Disk("vdb", IMAGES + "shared.raw", null)))
            .build();
    DomainState other =
        DomainState.builder("legacy-02", 1, 1024)
            .disks(List.of(new DomainState.Disk("vda", IMAGES + "shared.raw", null)))
            .build();
    Plan result = new Plan(List.of(d, other), Map.of(), false, true);
    assertThat(result.getToDelete().get("legacy-01"))
        .containsExactly(IMAGES + "legacy-01-disk0.img");
    assertThat(result.getKept().get("legacy-01"))
        .containsExactly(IMAGES + "shared.raw - also attached to 'legacy-02', left as is");
  }

  @Test
  void noDeleteFlag_keepsDataDisksToo() {
    DomainState d =
        DomainState.builder("old-db", 2, 2048)
            .metadata("old-db", "1", "mnemosyne")
            .disks(List.of(new DomainState.Disk("vdb", IMAGES + "old-db-data.qcow2", "data")))
            .build();
    Plan result = new Plan(List.of(d), Map.of(), true);
    assertThat(result.getToDelete()).isEmpty();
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
