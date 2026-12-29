package com.mnemosyne.app.libvirt;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.InitMarker;
import com.mnemosyne.app.model.Plan;
import com.mnemosyne.app.model.Preflight;
import com.mnemosyne.app.model.Server;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@DisplayName("Harmonia against libvirt's test driver")
public class HarmoniaLibvirtIT extends HarmoniaLibvirtTestSupport {

  // Tests

  @Test
  void aNewVm_isDefinedFromTheShippedTemplate_runningPendingAndWithItsDisksRecorded()
      throws Exception {
    // Arrange
    Server web = server("web-01");
    web.setAutostart(true);
    web.setExtraDisks(List.of(extraDisk("data", 5)));
    // Act
    Harmonia h = apply(inventory(web), 1);
    // Assert
    assertThat(h.failures()).isZero();
    DomainState s = state("web-01");
    assertThat(s.managed()).isTrue();
    assertThat(s.serverId()).isEqualTo("web-01");
    assertThat(s.cpu()).isEqualTo(2);
    assertThat(s.ram()).isEqualTo(1024);
    assertThat(s.active()).isTrue();
    assertThat(s.autostart()).isTrue();
    assertThat(s.init().isPending()).isTrue();
    // The root disk was found in the pool, so it is not Mnemosyne's; the data disk was created.
    assertThat(s.diskPaths())
        .containsExactly(IMAGES + "web-01.qcow2", IMAGES + "web-01-data.qcow2");
    assertThat(s.reusedPaths()).containsExactly(IMAGES + "web-01.qcow2");
    assertThat(s.ownedPaths()).containsExactly(IMAGES + "web-01-data.qcow2");
    assertThat(volumeExists(IMAGES + "web-01-data.qcow2")).isTrue();
  }

  @Test
  void severalVmsAppliedInParallel_allEndUpOnTheHost() throws Exception {
    // Act
    Harmonia h = apply(inventory(server("web-01"), server("web-02")), 2);
    // Assert
    assertThat(h.failures()).isZero();
    assertThat(state("web-01").active()).isTrue();
    assertThat(state("web-02").active()).isTrue();
  }

  @Test
  void aPhoneHome_isWrittenToLibvirt_andTheNextRunHasNothingToDo() throws Exception {
    // Arrange
    Server web = server("web-01");
    web.setExtraDisks(List.of(extraDisk("data", 5)));
    // Act
    createAndInitialize(web);
    // Assert: the marker libvirt now stores, and a plan built from it
    InitMarker init = state("web-01").init();
    assertThat(init.isFinished()).isTrue();
    assertThat(init.finished()).isNotNull();
    assertThat(capacityBytes(IMAGES + "web-01.qcow2")).isEqualTo(20L << 30);
    assertThat(state("web-01").reusedPaths()).containsExactly(IMAGES + "web-01.qcow2");
    assertThat(state("web-01").ownedPaths()).containsExactly(IMAGES + "web-01-data.qcow2");

    Harmonia next = new Harmonia("it", connect);
    Plan plan = next.plan(inventory(web), false);
    assertThat(plan.getToCreate()).isEmpty();
    assertThat(plan.getToUpdate()).isEmpty();
    assertThat(plan.getToDelete()).isEmpty();
    assertThat(plan.getPendingInit()).isEmpty();
    assertThat(next.preflight().ok()).isTrue();
  }

  @ParameterizedTest
  @ValueSource(ints = {19, 25})
  void incompatibleRootVolumeBlocksCreationAndTheNextPlan(int requested) throws Exception {
    Server web = server("web-01");
    web.setDisk(requested);
    Harmonia first = new Harmonia("it", connect);
    Plan plan = first.plan(inventory(web), false);
    Preflight preflight = first.preflight();
    plan.print("it", false, preflight);
    assertThat(out.toString(StandardCharsets.UTF_8))
        .contains("blocked", "web-01.qcow2", "20G", requested + "G");
    assertThat(connect.listAllDomains(0)).isEmpty();

    first.reconcile(1);
    assertThat(first.failures()).isOne();
    assertThat(connect.listAllDomains(0)).isEmpty();
    assertThat(capacityBytes(IMAGES + "web-01.qcow2")).isEqualTo(20L << 30);

    Harmonia next = new Harmonia("it", connect);
    next.plan(inventory(web), false);
    assertThat(next.preflight().blockers("web-01"))
        .isNotEmpty()
        .isEqualTo(preflight.blockers("web-01"));
  }

  @Test
  void metadataUpdatePreservesSpecialCharactersInOwnedAndReusedPaths() throws Exception {
    Server web = server("web-01");
    String owned = "/images/R&D/web-01.qcow2";
    String reused = "/images/<team's \"data\">/web-01-data.qcow2";
    web.setVolPath(owned);
    web.setExtraDisks(List.of(extraDisk("data", 5)));
    web.getExtraVolPaths().put("data", reused);
    web.getReusedVolPaths().add(reused);
    web.setInit(InitMarker.pending(Instant.now()));
    connect.domainDefineXML(web.buildServerXml()).free();

    InitMarker finished = web.getInit().finish(Instant.now());
    new DomainOps(connect)
        .writeMetadata(
            web.getName(),
            web.buildMnemosyneMetadataXml(List.of(owned), List.of(reused), finished));

    DomainState updated = state(web.getName());
    assertThat(updated.ownedPaths()).containsExactly(owned);
    assertThat(updated.reusedPaths()).containsExactly(reused);
    assertThat(updated.init()).isEqualTo(finished);
  }

  @Test
  void aVmThatNeverPhonedHome_isPendingOnTheNextRun() throws Exception {
    // Arrange
    Server web = server("web-01");
    apply(inventory(web), 1);
    // Act
    Harmonia next = new Harmonia("it", connect);
    next.plan(inventory(web), false);
    // Assert
    assertThat(next.pendingInit()).containsExactly("web-01");
  }

  @ParameterizedTest
  @CsvSource({
    "'launch:',true",
    "'launch: null',true",
    "'launch: true',true",
    "'launch: false',false"
  })
  void inventoryLaunchControlsThePlanAndPowerState(String yaml, boolean running) throws Exception {
    createAndInitialize(server("web-01"));
    Server wanted = server("web-01");
    new YAMLMapper().readerForUpdating(wanted).readValue(yaml);

    Plan plan = new Harmonia("it", connect).plan(inventory(wanted), false);
    assertThat(plan.getToUpdate().isEmpty()).isEqualTo(running);
    assertThat(apply(inventory(wanted), 1).failures()).isZero();
    assertThat(state("web-01").active()).isEqualTo(running);
  }

  @Test
  void launchFalse_bootsTheVmForCloudInit_andSettleShutsItDown() throws Exception {
    // Arrange
    Server web = server("web-01");
    web.setLaunch(false);
    // Act
    Harmonia h = apply(inventory(web), 1);
    // Assert
    assertThat(h.failures()).isZero();
    assertThat(state("web-01").active()).isFalse();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("cloud-init did not finish");
  }
}
