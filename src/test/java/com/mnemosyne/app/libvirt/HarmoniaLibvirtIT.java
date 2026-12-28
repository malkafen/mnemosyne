package com.mnemosyne.app.libvirt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import com.mnemosyne.app.http.CloudInitServer;
import com.mnemosyne.app.model.CpuMode;
import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.ExtraDisk;
import com.mnemosyne.app.model.InitMarker;
import com.mnemosyne.app.model.Plan;
import com.mnemosyne.app.model.Preflight;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.model.Templates;
import com.mnemosyne.app.utils.XmlUtil;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;
import org.libvirt.StorageVol;
import org.mockito.ArgumentCaptor;

/**
 * The reconciler against real libvirt: libvirt-java, JNA and libvirt's own XML handling, with the
 * in-memory test driver standing in for the hypervisor. The unit tests mock {@link Connect}, so
 * they cannot tell whether libvirt accepts what Mnemosyne sends it or hands back what Mnemosyne
 * expects to read; this is where that is checked.
 *
 * <p>Each test opens its own {@code test:///} connection to {@code libvirt/test-node.xml}, which
 * gives it a private host in that file's state. A "run" is a new {@link Harmonia} on the same
 * connection, so a second run sees what the first one left behind, as it would on a real host.
 *
 * <p>What the driver cannot do decides what is not covered here: it has no volume resize, no block
 * resize and no attach to the persistent config, so growing a disk and adding one to an existing VM
 * stay with the unit tests. For the same reason a root disk is never cloned here but found in the
 * pool, except in the one test that is about the clone being taken back.
 *
 * <p>Needs the libvirt client library ({@code libvirt0}); no daemon, no KVM and no network. Run
 * with {@code mvn verify}.
 */
@DisplayName("Harmonia against libvirt's test driver")
public class HarmoniaLibvirtIT {

  private static final String IMAGES = "/var/lib/libvirt/images/";
  private static final String BASE_IMAGE = "debian-13-genericcloud-amd64.qcow2";

  private Connect connect;
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private PrintStream stdout;

  /**
   * Skips the class on a machine without the libvirt client library, instead of failing every test
   * with the same link error. In CI (GitHub sets {@code CI=true}) a missing library is a broken job
   * and still fails.
   */
  @BeforeAll
  static void libvirtPresent() {
    try {
      new Connect("test:///default").close();
    } catch (UnsatisfiedLinkError | NoClassDefFoundError | LibvirtException e) {
      if ("true".equals(System.getenv("CI"))) throw new IllegalStateException(e);
      Assumptions.abort(
          "libvirt client library not found - install libvirt0 (apt) or libvirt (brew),"
              + " and on macOS run with -Djna.library.path=/opt/homebrew/lib");
    }
  }

  @BeforeEach
  void openHost() throws Exception {
    Path node = Path.of(HarmoniaLibvirtIT.class.getResource("/libvirt/test-node.xml").toURI());
    connect = new Connect("test://" + node.toAbsolutePath());
    stdout = System.out;
    System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
  }

  @AfterEach
  void closeHost() throws LibvirtException {
    System.setOut(stdout);
    CloudInitServer.clear();
    if (connect != null) connect.close();
  }

  // Inventory

  /** The shipped domain and volume templates, so libvirt is shown exactly what users run. */
  private static Templates templates() {
    Templates t = new Templates();
    t.setServerTmpl("templates/server.xml");
    t.setVolTmpl("templates/volume.xml");
    t.setMetaDataTmpl(HarmoniaLibvirtIT.class.getResource("/meta-data.yml").getPath());
    t.setUserDataTmpl(HarmoniaLibvirtIT.class.getResource("/user-data.yml").getPath());
    t.setNetworkConfigTmpl(HarmoniaLibvirtIT.class.getResource("/network-config.yml").getPath());
    return t;
  }

  private static Server server(String id) {
    Server s = new Server();
    s.setId(id);
    s.setCpu(2);
    s.setRam(1024);
    s.setDisk(20);
    s.setPool("default");
    s.setNetwork("default");
    s.setIp("192.168.122.40/24");
    s.setGateway("192.168.122.1");
    s.setVolLookup(BASE_IMAGE);
    s.setMetaUrl("http://192.168.122.1:8080/cloud-init/");
    s.setTemplates(templates());
    return s;
  }

  private static ExtraDisk extraDisk(String name, int sizeGiB) {
    ExtraDisk d = new ExtraDisk();
    d.setName(name);
    d.setSize(sizeGiB);
    d.setPool("default");
    return d;
  }

  private static Map<String, Server> inventory(Server... servers) {
    Map<String, Server> m = new LinkedHashMap<>();
    for (Server s : servers) m.put(s.getId(), s);
    return m;
  }

  // Runs

  /** One run: plan, preflight, apply. Returns the Harmonia so the caller can read what it did. */
  private Harmonia apply(Map<String, Server> servers, int parallel) throws LibvirtException {
    Harmonia h = new Harmonia("it", connect);
    h.plan(servers, false);
    assertThat(h.preflight().getProblems()).isEmpty();
    h.reconcile(parallel);
    h.settle(parallel);
    return h;
  }

  /** Creates the servers and has every one of them phone home, as a finished first run would. */
  private void createAndInitialize(Server... servers) throws Exception {
    Harmonia h = apply(inventory(servers), 1);
    assertThat(h.failures()).isZero();
    for (Server s : servers) assertThat(phoneHome(s.getName(), state(s.getName()))).isEqualTo(200);
  }

  /** What cloud-init's phone_home does at the end of the guest's first boot. */
  private static int phoneHome(String name, DomainState state) throws Exception {
    HttpExchange exchange = mock(HttpExchange.class);
    when(exchange.getRequestURI())
        .thenReturn(URI.create("/cloud-init/" + name + "/" + state.init().token() + "/phone-home"));
    when(exchange.getRequestMethod()).thenReturn("POST");
    when(exchange.getRequestBody())
        .thenReturn(new ByteArrayInputStream("instance_id=x".getBytes(StandardCharsets.UTF_8)));
    when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
    when(exchange.getResponseHeaders()).thenReturn(new Headers());
    new CloudInitServer.CloudInitHandler().handle(exchange);
    ArgumentCaptor<Integer> status = ArgumentCaptor.forClass(Integer.class);
    verify(exchange).sendResponseHeaders(status.capture(), anyLong());
    return status.getValue();
  }

  // The host, as libvirt reports it

  private DomainState state(String name) throws LibvirtException {
    Domain d = connect.domainLookupByName(name);
    try {
      return XmlUtil.getShortState(d.getXMLDesc(Domain.XMLFlags.INACTIVE))
          .withRuntime(d.isActive() == 1, d.getAutostart());
    } finally {
      d.free();
    }
  }

  private long capacityBytes(String path) throws LibvirtException {
    StorageVol volume = connect.storageVolLookupByPath(path);
    try {
      return volume.getInfo().capacity;
    } finally {
      volume.free();
    }
  }

  private boolean volumeExists(String path) {
    try {
      StorageVol v = connect.storageVolLookupByPath(path);
      v.free();
      return true;
    } catch (LibvirtException e) {
      return false;
    }
  }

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

  @ParameterizedTest
  @CsvSource({"true,true", "true,false", "false,true", "false,false"})
  void renamePreservesIdentityAndDisksAndConverges(boolean running, boolean launch)
      throws Exception {
    Server web = server("web-01");
    web.setAutostart(true);
    web.setExtraDisks(List.of(extraDisk("data", 5)));
    createAndInitialize(web);
    Domain original = connect.domainLookupByName("web-01");
    String uuid;
    try {
      uuid = original.getUUIDString();
      if (!running) original.destroy();
    } finally {
      original.free();
    }
    DomainState before = state("web-01");
    web.setName("renamed");
    web.setCpuMode(CpuMode.HOST_PASSTHROUGH);
    web.setCpu(3);
    web.setRam(1536);
    web.setLaunch(launch);
    Harmonia preview = new Harmonia("it", connect);
    Plan plan = preview.plan(inventory(web), false);
    plan.print("it", false, preview.preflight());
    String printed = out.toString(StandardCharsets.UTF_8);
    if (running)
      assertThat(printed)
          .contains(
              "WARNING: Renaming will shut down this VM",
              launch ? "restart under the new name" : "remain off");
    else assertThat(printed).doesNotContain("WARNING: Renaming");
    assertThat(state("web-01").active()).isEqualTo(running);
    Harmonia h = apply(inventory(web), 1);
    assertThat(h.failures()).isZero();
    Domain renamed = connect.domainLookupByUUIDString(uuid);
    try {
      assertThat(renamed.getName()).isEqualTo("renamed");
    } finally {
      renamed.free();
    }
    DomainState after = state("renamed");
    assertThat(after.diskPaths()).isEqualTo(before.diskPaths());
    assertThat(after.ownedPaths()).isEqualTo(before.ownedPaths());
    assertThat(after.serverId()).isEqualTo(web.getId());
    assertThat(after.autostart()).isTrue();
    assertThat(after.active()).isEqualTo(launch);
    assertThat(after.cpu()).isEqualTo(3);
    assertThat(after.cpuMode()).isEqualTo("host-passthrough");
    assertThat(after.ram()).isEqualTo(1536);
    assertThat(h.plan(inventory(web), false).getToUpdate()).isEmpty();
  }

  @Test
  void failedOfflineUpdateRestartsOnlyTheRenamedVm() throws Exception {
    createAndInitialize(server("web-01"));
    DomainState original = state("web-01");
    DomainOps domains = new DomainOps(connect);
    assertThatThrownBy(
            () ->
                domains.renameDomain(
                    original,
                    "renamed",
                    true,
                    pinned -> {
                      throw new IllegalStateException("offline update failed");
                    }))
        .hasMessageContaining("offline update failed");
    assertThat(state("renamed").uuid()).isEqualTo(original.uuid());
    assertThat(state("renamed").active()).isTrue();
  }

  @Test
  void aVmStartedAfterPlanningIsNotShutDownWithoutTheWarning() throws Exception {
    createAndInitialize(server("web-01"));
    DomainOps domains = new DomainOps(connect);
    DomainState expected = state("web-01").withRuntime(false, false);
    assertThatThrownBy(() -> domains.renameDomain(expected, "renamed", true, pinned -> {}))
        .hasMessageContaining("started since planning");
    assertThat(state("web-01").active()).isTrue();
  }

  @Test
  void replacementWithTheSameNameAndMetadataIsUntouched() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web);
    web.setName("renamed");
    web.setCpu(3);
    web.setRam(1536);
    web.setAutostart(true);
    Harmonia h = new Harmonia("it", connect);
    h.plan(inventory(web), false);

    Domain old = connect.domainLookupByName("web-01");
    String xml;
    try {
      xml =
          old.getXMLDesc(Domain.XMLFlags.INACTIVE)
              .replace(old.getUUIDString(), java.util.UUID.randomUUID().toString());
      old.destroy();
      old.undefine();
    } finally {
      old.free();
    }
    Domain replacement = connect.domainDefineXML(xml);
    try {
      replacement.create();
      DomainState before = state("web-01");
      h.reconcile(1);
      assertThat(h.failures()).isOne();
      assertThat(state("web-01")).isEqualTo(before);
    } finally {
      replacement.free();
    }
  }

  @Test
  void duplicateManagedIdentityBlocksPlanning() throws Exception {
    createAndInitialize(server("web-01"));
    Domain original = connect.domainLookupByName("web-01");
    try {
      String clone =
          original
              .getXMLDesc(Domain.XMLFlags.INACTIVE)
              .replace(original.getUUIDString(), java.util.UUID.randomUUID().toString())
              .replace("<name>web-01</name>", "<name>clone</name>");
      connect.domainDefineXML(clone).free();
    } finally {
      original.free();
    }
    Harmonia h = new Harmonia("it", connect);
    assertThatThrownBy(() -> h.plan(inventory(server("web-01")), false))
        .hasMessageContaining("Duplicate serverId 'web-01'")
        .hasMessageContaining("'clone'");
  }

  @Test
  void staleConfigBlocksShutdownAndOfflineUpdates() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web);
    web.setName("renamed");
    web.setCpu(3);
    Harmonia h = new Harmonia("it", connect);
    h.plan(inventory(web), false);
    new DomainOps(connect).updateAutostart("web-01", true);
    DomainState before = state("web-01");
    h.reconcile(1);
    assertThat(h.failures()).isOne();
    assertThat(state("web-01")).isEqualTo(before);
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("changed - run --plan again");
  }

  @Test
  void nameTakenAfterPreflightLeavesBothDomainsUntouched() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web);
    web.setName("renamed");
    web.setRam(1536);
    web.setLaunch(false);
    Harmonia h = new Harmonia("it", connect);
    h.plan(inventory(web), false);
    assertThat(h.preflight().ok()).isTrue();
    connect
        .domainDefineXML(
            "<domain type='test'><name>renamed</name><memory>262144</memory><vcpu>1</vcpu><os><type>hvm</type></os></domain>")
        .free();
    DomainState source = state("web-01");
    DomainState occupant = state("renamed");

    h.reconcile(1);

    assertThat(h.failures()).isOne();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("already in use");
    assertThat(state("web-01")).isEqualTo(source);
    assertThat(state("renamed")).isEqualTo(occupant);
  }

  @Test
  void offlineUpdateAndRecoveryCannotFollowAReusedTargetName() throws Exception {
    createAndInitialize(server("web-01"));
    DomainState original = state("web-01");
    assertThat(original.active()).isTrue();
    String replacementUuid = java.util.UUID.randomUUID().toString();
    DomainOps domains = new DomainOps(connect);
    assertThatThrownBy(
            () ->
                domains.renameDomain(
                    original,
                    "renamed",
                    true,
                    pinned -> {
                      Domain renamed = connect.domainLookupByUUIDString(original.uuid());
                      try {
                        String xml =
                            renamed
                                .getXMLDesc(Domain.XMLFlags.INACTIVE)
                                .replace(original.uuid(), replacementUuid);
                        renamed.undefine();
                        connect.domainDefineXML(xml).free();
                      } finally {
                        renamed.free();
                      }
                      pinned.updateCpu("renamed", 3);
                    }))
        .isInstanceOfSatisfying(
            LibvirtException.class,
            e -> {
              assertThat(e.getError().getCode())
                  .isEqualTo(org.libvirt.Error.ErrorNumber.VIR_ERR_NO_DOMAIN);
              assertThat(e.getSuppressed()).hasSize(1);
              assertThat(e.getSuppressed()[0])
                  .isInstanceOfSatisfying(
                      LibvirtException.class,
                      restart ->
                          assertThat(restart.getError().getCode())
                              .isEqualTo(org.libvirt.Error.ErrorNumber.VIR_ERR_NO_DOMAIN));
            });
    DomainState replacement = state("renamed");
    assertThat(replacement.uuid()).isEqualTo(replacementUuid);
    assertThat(replacement.cpu()).isEqualTo(original.cpu());
    assertThat(replacement.active()).isFalse();
  }

  @ParameterizedTest
  @CsvSource({"false,true", "true,false", "false,false"})
  void offlineUpdateFailureDoesNotStartAVmUnlessRestoringService(boolean running, boolean launch)
      throws Exception {
    createAndInitialize(server("web-01"));
    DomainOps domains = new DomainOps(connect);
    if (!running) domains.shutdownDomain("web-01");
    DomainState original = state("web-01");
    assertThatThrownBy(
            () ->
                domains.renameDomain(
                    original,
                    "renamed",
                    launch,
                    pinned -> {
                      throw new IllegalStateException("offline update failed");
                    }))
        .hasMessage("offline update failed");
    DomainState renamed = state("renamed");
    assertThat(renamed.uuid()).isEqualTo(original.uuid());
    assertThat(renamed.active()).isFalse();
  }

  @ParameterizedTest
  @CsvSource({"root,true", "data,false"})
  void renameAndDiskGrowthAreBlockedEvenIfTheGuestStartsOrTheDiskChanges(
      String disk, boolean startGuest) throws Exception {
    Server web = server("web-01");
    web.setExtraDisks(List.of(extraDisk("data", 5)));
    createAndInitialize(web);
    DomainOps domains = new DomainOps(connect);
    domains.shutdownDomain("web-01");
    web.setLaunch(false);
    web.setName("renamed");
    if (disk.equals("root")) web.setDisk(30);
    else web.setExtraDisks(List.of(extraDisk("data", 10)));
    Harmonia h = new Harmonia("it", connect);
    Plan plan = h.plan(inventory(web), false);
    assertThat(plan.getToUpdate().get(web.getId()).toGrow()).hasSize(1);
    Preflight preflight = h.preflight();
    assertThat(preflight.blockers(web.getId()).toString()).contains("separate runs");
    plan.print("it", false, preflight);
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("blocked", "separate runs");

    String plannedVolume = plan.getToUpdate().get(web.getId()).toGrow().get(0).path();
    long capacityBefore = capacityBytes(plannedVolume);
    String replacementVolume = IMAGES + "web-02.qcow2";
    long replacementCapacityBefore = capacityBytes(replacementVolume);
    if (startGuest) domains.startDomain("web-01");
    else {
      Domain source = connect.domainLookupByName("web-01");
      try {
        String xml = source.getXMLDesc(Domain.XMLFlags.INACTIVE);
        String oldPath = IMAGES + "web-01-data.qcow2";
        assertThat(xml).contains("file='" + oldPath + "'");
        connect
            .domainDefineXML(
                xml.replace("file='" + oldPath + "'", "file='" + replacementVolume + "'"))
            .free();
      } finally {
        source.free();
      }
    }

    DomainState before = state("web-01");
    if (!startGuest)
      assertThat(before.diskPaths()).contains(replacementVolume).doesNotContain(plannedVolume);
    out.reset();
    h.reconcile(1);
    assertThat(h.failures()).isOne();
    assertThat(out.toString(StandardCharsets.UTF_8)).contains("separate runs");
    assertThat(state("web-01")).isEqualTo(before);
    assertThat(domains.isDefined("renamed")).isFalse();
    assertThat(capacityBytes(plannedVolume)).isEqualTo(capacityBefore);
    assertThat(capacityBytes(replacementVolume)).isEqualTo(replacementCapacityBefore);
  }

  @Test
  void missingNativeRenameSupportIsReportedBeforeGuestShutdown() throws Exception {
    createAndInitialize(server("web-01"));
    DomainState before = state("web-01");
    try (var binding = org.mockito.Mockito.mockStatic(org.libvirt.DomainRename.class)) {
      binding
          .when(org.libvirt.DomainRename::prepare)
          .thenThrow(new IllegalStateException("missing native symbol"));
      assertThatThrownBy(
              () -> new DomainOps(connect).renameDomain(before, "renamed", false, pinned -> {}))
          .hasMessage("missing native symbol");
    }
    assertThat(state("web-01")).isEqualTo(before);
  }

  @Test
  void occupiedNameBlocksRename() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web, server("web-02"));
    web.setName("web-02");
    Harmonia h = new Harmonia("it", connect);
    Plan plan = h.plan(inventory(web), false);
    assertThat(plan.getToUpdate().get("web-01").diff()).contains("name web-01->web-02");
    assertThat(h.preflight().blockers("web-01").toString()).contains("already in use");
  }

  @Test
  void cpuPassthroughCanBeEnabledAndRevertedWithoutRestartingTheGuest() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web);
    DomainState before = state(web.getName());
    assertThat(before.cpuMode()).isEqualTo("host-model");

    web.setCpuMode(CpuMode.HOST_PASSTHROUGH);
    Harmonia h = apply(inventory(web), 1);
    assertThat(h.failures()).isZero();
    assertThat(out.toString(StandardCharsets.UTF_8))
        .contains("cpuMode host-model->host-passthrough, applies after restart");
    DomainState after = state(web.getName());
    assertThat(after.cpuMode()).isEqualTo("host-passthrough");
    assertThat(after.active()).isTrue();
    Domain live = connect.domainLookupByName(web.getName());
    try {
      assertThat(XmlUtil.getShortState(live.getXMLDesc(0)).cpuMode()).isEqualTo("host-model");
    } finally {
      live.free();
    }
    assertThat(after.cpu()).isEqualTo(before.cpu());
    assertThat(after.uuid()).isEqualTo(before.uuid());
    assertThat(after.init()).isEqualTo(before.init());
    assertThat(h.plan(inventory(web), false).getToUpdate()).isEmpty();

    web.setCpuMode(null);
    assertThat(h.plan(inventory(web), false).getToUpdate()).isEmpty();
    web.setCpuMode(CpuMode.HOST_MODEL);
    assertThat(apply(inventory(web), 1).failures()).isZero();
    assertThat(state(web.getName())).isEqualTo(before);
  }

  @Test
  void nextBootUsesRequestedModeEvenWhenTheInventoryNoLongerSpecifiesIt() throws Exception {
    Server web = server("web-01");
    createAndInitialize(web);
    String uuid = state(web.getName()).uuid();
    web.setCpuMode(CpuMode.HOST_PASSTHROUGH);
    assertThat(apply(inventory(web), 1).failures()).isZero();
    web.setCpuMode(null);
    web.setLaunch(false);
    assertThat(apply(inventory(web), 1).failures()).isZero();
    assertThat(state(web.getName()).active()).isFalse();
    web.setLaunch(true);
    assertThat(apply(inventory(web), 1).failures()).isZero();
    Domain running = connect.domainLookupByUUIDString(uuid);
    try {
      assertThat(running.isActive()).isOne();
      assertThat(XmlUtil.getShortState(running.getXMLDesc(0)).cpuMode())
          .isEqualTo("host-passthrough");
    } finally {
      running.free();
    }
  }

  @Test
  void cpuPassthroughIsAppliedAtCreation() throws Exception {
    Server web = server("web-01");
    web.setCpuMode(CpuMode.HOST_PASSTHROUGH);
    createAndInitialize(web);
    assertThat(state(web.getName()).cpuMode()).isEqualTo("host-passthrough");
  }

  @Test
  void anUpdate_changesCpuRamAutostartAndPower_inThePersistentConfig() throws Exception {
    // Arrange
    createAndInitialize(server("web-01"));
    Server wanted = server("web-01");
    wanted.setCpu(4);
    wanted.setCpuMode(CpuMode.HOST_PASSTHROUGH);
    wanted.setRam(2048);
    wanted.setAutostart(true);
    wanted.setLaunch(false);
    // Act
    Harmonia h = apply(inventory(wanted), 1);
    // Assert
    assertThat(h.failures()).isZero();
    DomainState s = state("web-01");
    assertThat(s.cpu()).isEqualTo(4);
    assertThat(s.cpuMode()).isEqualTo("host-passthrough");
    assertThat(s.ram()).isEqualTo(2048);
    assertThat(s.autostart()).isTrue();
    assertThat(s.active()).isFalse();
    // The RAM change redefines the domain; the record of what it owns must survive that.
    assertThat(s.init().isFinished()).isTrue();
    assertThat(s.reusedPaths()).containsExactly(IMAGES + "web-01.qcow2");
  }

  @Test
  void aVmDroppedFromTheInventory_isDeleted_withTheVolumesItCreatedButNotTheOnesItFound()
      throws Exception {
    // Arrange
    Server web = server("web-01");
    web.setExtraDisks(List.of(extraDisk("data", 5)));
    createAndInitialize(web, server("web-02"));
    // Act
    Harmonia h = apply(inventory(server("web-02")), 1);
    // Assert
    assertThat(h.failures()).isZero();
    assertThatThrownBy(() -> connect.domainLookupByName("web-01"))
        .isInstanceOf(LibvirtException.class);
    assertThat(volumeExists(IMAGES + "web-01-data.qcow2")).isFalse();
    assertThat(volumeExists(IMAGES + "web-01.qcow2")).isTrue();
    assertThat(state("web-02").active()).isTrue();
  }

  @Test
  void deleteDisable_leavesAVmDroppedFromTheInventoryAlone() throws Exception {
    // Arrange
    createAndInitialize(server("web-01"));
    // Act
    Harmonia h = new Harmonia("it", connect);
    Plan plan = h.plan(Map.of(), true);
    h.reconcile(1);
    // Assert
    assertThat(plan.getToDelete()).isEmpty();
    assertThat(state("web-01").active()).isTrue();
  }

  @Test
  void joiningAnEmptyGroupLeavesManagedDomainsAlone() throws Exception {
    createAndInitialize(server("web-01"));
    DomainState before = state("web-01");
    Harmonia h = new Harmonia("it", connect);
    h.plan(Map.of(), false);
    assertThat(h.joinPreflight().ok()).isTrue();

    h.join(1);

    assertThat(h.failures()).isZero();
    assertThat(state("web-01")).isEqualTo(before);
  }

  @Test
  void anUnmanagedDomain_isNeverTouched_andJoinAdoptsIt() throws Exception {
    // Arrange: a domain somebody defined by hand, under a name the inventory uses
    connect
        .domainDefineXML(
            "<domain type='test'><name>legacy</name><memory unit='MiB'>1024</memory>"
                + "<vcpu>2</vcpu><os><type arch='x86_64'>hvm</type></os></domain>")
        .free();
    Harmonia untouched = apply(Map.of(), 1);
    assertThat(untouched.failures()).isZero();
    assertThat(state("legacy").managed()).isFalse();
    // Act
    Harmonia h = new Harmonia("it", connect);
    Plan plan = h.plan(inventory(server("legacy")), false);
    h.join(1);
    // Assert
    assertThat(plan.getToCreate()).isEmpty();
    assertThat(plan.getToAdopt()).containsOnlyKeys("legacy");
    DomainState s = state("legacy");
    assertThat(s.managed()).isTrue();
    assertThat(s.serverId()).isEqualTo("legacy");
    assertThat(s.init().state()).isEqualTo(InitMarker.ADOPTED);
    assertThat(s.ownedPaths()).isEmpty();
  }

  @Test
  void aSandboxVm_isNeverAdoptedCreatedOrDeleted_andItsNameBlocksTheRun() throws Exception {
    String sb = "sb-0123456789abcdef0123456789abcdef";
    connect
        .domainDefineXML(
            "<domain type='test'><name>"
                + sb
                + "</name><memory unit='MiB'>1024</memory><vcpu>2</vcpu>"
                + "<os><type arch='x86_64'>hvm</type></os><metadata>"
                + "<mnem:mnemosyne xmlns:mnem='"
                + XmlUtil.MNEM_NS
                + "'><mnem:managedBy>mnemosyne-sandbox</mnem:managedBy></mnem:mnemosyne>"
                + "</metadata></domain>")
        .free();
    Harmonia h = new Harmonia("it", connect);
    Plan plan = h.plan(inventory(server(sb)), false, true);
    Preflight preflight = h.preflight();
    Preflight joinPreflight = h.joinPreflight();
    h.join(1);
    h.reconcile(1);
    String reason =
        "name '" + sb + "' is reserved for sandbox VMs (sb-<32 hex>) - choose another name";
    assertThat(preflight.blockers(sb)).containsExactly(reason);
    assertThat(joinPreflight.blockers(sb)).containsExactly(reason);
    assertThat(plan.getToAdopt()).isEmpty();
    assertThat(plan.getToCreate()).isEmpty();
    assertThat(plan.getToDelete()).isEmpty();
    DomainState s = state(sb);
    assertThat(s.sandbox()).isTrue();
    assertThat(s.serverId()).isNull();
    assertThat(volumeExists(IMAGES + sb + ".qcow2")).isFalse();
    assertThat(connect.listAllDomains(0)).hasSize(1);
  }

  @Test
  void preflight_findsWhatIsMissingOnTheHost_andNothingIsApplied() throws Exception {
    // Arrange
    Server noPool = server("web-01");
    noPool.setPool("fast-ssd");
    Server noImage = server("web-02");
    noImage.setVolLookup("rocky-9.qcow2");
    Server noNetwork = server("db-01");
    noNetwork.setNetwork("host-bridge");
    Harmonia h = new Harmonia("it", connect);
    h.plan(inventory(noPool, noImage, noNetwork), false);
    // Act
    Preflight preflight = h.preflight();
    // Assert
    assertThat(preflight.getProblems().keySet())
        .extracting(Preflight.Problem::resource)
        .contains("pool 'fast-ssd'", "image 'rocky-9.qcow2'", "network 'host-bridge'");
    assertThat(preflight.blockers("web-01")).isNotEmpty();
    assertThat(preflight.blockers("web-02")).isNotEmpty();
    assertThat(preflight.blockers("db-01")).isNotEmpty();
    assertThat(connect.listAllDomains(0)).isEmpty();
  }

  @Test
  void aCloneThatCannotBeBroughtToSize_isTakenBack_andTheVmIsSkipped() throws Exception {
    // Arrange: no db-01.qcow2 in the pool, so the root disk is cloned from the base image, and the
    // test driver refuses the resize that follows.
    Server db = server("db-01");
    // Act
    Harmonia h = apply(inventory(db), 1);
    // Assert
    assertThat(h.failures()).isEqualTo(1);
    assertThat(volumeExists(IMAGES + "db-01.qcow2")).isFalse();
    assertThat(volumeExists(IMAGES + BASE_IMAGE)).isTrue();
    assertThat(connect.listAllDomains(0)).isEmpty();
    assertThat(CloudInitServer.unfinished()).doesNotContain("db-01");
  }

  @Test
  void twoGroupsOnOneHypervisor_areRefused_whateverAddressReachedIt() throws Exception {
    // Arrange: a second connection to the same node, as a group naming the host by another address.
    Path node = Path.of(HarmoniaLibvirtIT.class.getResource("/libvirt/test-node.xml").toURI());
    Connect second = new Connect("test://" + node.toAbsolutePath());
    try {
      List<Harmonia> groups =
          List.of(new Harmonia("by-ip", connect), new Harmonia("by-name", second));
      assertThatThrownBy(() -> Harmonia.refuseSharedHypervisors(groups))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("'by-ip' and 'by-name' reach the same hypervisor");
    } finally {
      second.close();
    }
  }
}
