package com.mnemosyne.app.model;

import static org.assertj.core.api.Assertions.assertThat;

import com.mnemosyne.app.model.DomainState.Disk;
import java.util.List;
import org.junit.jupiter.api.Test;

class DomainStateTest {
  private static final List<Disk> DISKS = List.of(new Disk("vda", "/img/root.qcow2", null));
  private static final List<String> DETACHED = List.of("/img/cache.qcow2");
  private static final List<String> REUSED = List.of("/img/data.qcow2");

  @Test
  void assumesFinishedWhenTheMarkerIsOmitted() {
    var state =
        DomainState.builder("web", 2, 4096)
            .metadata("server", "1", "mnemosyne")
            .disks(DISKS)
            .runtime(false, true)
            .build();
    assertThat(state)
        .isEqualTo(
            new DomainState(
                "web",
                2,
                null,
                4096,
                "server",
                "1",
                "mnemosyne",
                DISKS,
                false,
                true,
                List.of(),
                List.of(),
                InitMarker.ASSUMED_FINISHED,
                null));
    assertThat(state.init()).isSameAs(InitMarker.ASSUMED_FINISHED);
  }

  @Test
  void distinguishesDetachedOwnedVolumesFromReusedVolumes() {
    var detached =
        DomainState.builder("web", 2, 4096)
            .disks(DISKS)
            .runtime(true, false)
            .detachedOwned(DETACHED)
            .build();
    assertThat(detached.detachedOwned()).isEqualTo(DETACHED);
    assertThat(detached.reusedPaths()).isEmpty();
    assertThat(detached.init()).isSameAs(InitMarker.ASSUMED_FINISHED);

    var both =
        DomainState.builder("web", 2, 4096)
            .disks(DISKS)
            .runtime(true, false)
            .detachedOwned(DETACHED)
            .reusedPaths(REUSED)
            .build();
    assertThat(both.detachedOwned()).isEqualTo(DETACHED);
    assertThat(both.reusedPaths()).isEqualTo(REUSED);
    assertThat(both.init()).isSameAs(InitMarker.ASSUMED_FINISHED);
  }

  @Test
  void preservesAnExplicitlyAbsentMarker() {
    var state =
        DomainState.builder("web", 2, 4096)
            .metadata("server", "1", "mnemosyne")
            .disks(DISKS)
            .runtime(true, false)
            .detachedOwned(DETACHED)
            .reusedPaths(REUSED)
            .init(null)
            .build();
    assertThat(state)
        .isEqualTo(
            new DomainState(
                "web",
                2,
                null,
                4096,
                "server",
                "1",
                "mnemosyne",
                DISKS,
                true,
                false,
                DETACHED,
                REUSED,
                null,
                null));
  }
}
