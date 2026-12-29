package com.mnemosyne.app.model;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class PlanUpdateDiffTest {
  private static DomainState actual(String mode) {
    return new DomainState(
        "web",
        2,
        mode,
        1024,
        "web",
        "1",
        "mnemosyne",
        List.of(),
        true,
        false,
        List.of(),
        List.of(),
        InitMarker.ASSUMED_FINISHED,
        null);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = "host-model")
  void listsSettingsBeforeDiskChangesAndShowsThePreviousCpuMode(String mode) {
    var server = new Server();
    server.setName("frontend");
    server.setCpu(4);
    server.setCpuMode(CpuMode.HOST_PASSTHROUGH);
    server.setRam(2048);
    server.setAutostart(true);
    server.setLaunch(false);
    var logs = new ExtraDisk();
    logs.setName("logs");
    logs.setSize(10);
    var update =
        new Plan.Update(
            server,
            actual(mode),
            List.of(new Plan.DiskAttach(logs, "vdb")),
            List.of(new Plan.DiskGrow("root disk", "vda", "/images/web.qcow2", 20, 30)),
            List.of(),
            List.of());

    String previous = mode == null ? "default" : mode;
    assertThat(update.diff())
        .isEqualTo(
            "name web->frontend, cpu 2->4, cpuMode "
                + previous
                + "->host-passthrough, ram 1024->2048, autostart false->true, power on->off, "
                + "attach 'logs' 10G as vdb, grow root disk 20G->30G");
  }

  @Test
  void notesAndShrinksAloneProduceAnEmptyDiff() {
    var server = new Server();
    server.setName("web");
    server.setCpu(2);
    server.setRam(1024);
    var update =
        new Plan.Update(
            server,
            actual("host-model"),
            List.of(),
            List.of(),
            List.of(new Plan.DiskShrink("root disk", 20, 10)),
            List.of("unused disk"));

    assertThat(update.actionable()).isFalse();
    assertThat(update.diff()).isEmpty();
  }
}
