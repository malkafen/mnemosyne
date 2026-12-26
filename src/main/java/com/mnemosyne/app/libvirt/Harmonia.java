package com.mnemosyne.app.libvirt;

import com.mnemosyne.app.http.CloudInitServer;
import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.InitMarker;
import com.mnemosyne.app.model.Plan;
import com.mnemosyne.app.model.Preflight;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.output.Report;
import com.mnemosyne.app.utils.XmlUtil;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.libvirt.Connect;
import org.libvirt.LibvirtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * One hypervisor's share of the run: the plan for it, the checks in front of it, and the calls that
 * apply it.
 *
 * <p>Within a phase the VMs may be applied several at a time — see {@link HarmoniaPhase#phase} for
 * what that is allowed to touch. Everything a worker reaches from there is either its own ({@link
 * Server}, its own {@link Report} block) or built to be shared: {@link DomainOps}, {@link
 * StorageOps} and {@link NetworkOps} hold nothing but the connection, libvirt connections are safe
 * to call from several threads at once, and {@link CloudInitServer} keeps its seeds in concurrent
 * maps because the guests were always going to fetch them in parallel.
 */
public class Harmonia implements AutoCloseable {

  private final DomainOps domainOps;
  private final StorageOps storageOps;
  private final NetworkOps networkOps;
  private final HarmoniaUpdate update;
  private final HarmoniaCreate create;
  private final HarmoniaPhase phases;
  private final Connect connect;
  private final String group;
  private Plan plan;

  /**
   * The domains as they were when the plan was built. Kept so preflight can tell whether a volume
   * name Mnemosyne is about to use is already attached somewhere, without reading the host twice.
   */
  private List<DomainState> actual = List.of();

  /**
   * The ids of the VMs booted only so cloud-init could configure them; shut down in {@link
   * #settle}. Ids rather than servers, and a set rather than a list, because they are written by
   * however many workers are creating VMs at once: the order they went in carries no meaning, and
   * {@link #pendingStops()} reads them back in the plan's order instead.
   */
  private final Set<String> toSettle = ConcurrentHashMap.newKeySet();

  /**
   * How many entries this group gave up on, across every block it printed. A per-VM failure keeps
   * the run going, but it is still a failure, and {@code Mnemosyne} turns the total into the
   * process' exit code so that a run nobody watched is not mistaken for a clean one.
   *
   * <p>Only ever touched by the thread that drives the group, after a phase has finished and its
   * blocks have been folded in, so the count is one thread's arithmetic however many workers did
   * the work.
   */
  private int failures;

  private static final Logger log = LoggerFactory.getLogger(Harmonia.class);

  public Harmonia(
      String group, String user, String key, String host, int port, boolean skipHostKeyCheck)
      throws LibvirtException, IOException {
    this(group, Hypervisor.connect(user, key, host, port, skipHostKeyCheck));
  }

  /** Everything this class does goes through one connection; opening it is the only other step. */
  Harmonia(String group, Connect connect) {
    this.domainOps = new DomainOps(connect);
    this.storageOps = new StorageOps(connect);
    this.networkOps = new NetworkOps(connect);
    this.connect = connect;
    this.group = group;
    this.update = new HarmoniaUpdate(group, domainOps, new HarmoniaDiskOps(storageOps));
    this.create = new HarmoniaCreate(group, domainOps, storageOps, toSettle);
    this.phases = new HarmoniaPhase(group);
  }

  @Override
  public void close() throws LibvirtException {
    log.debug("Closing connection for Harmonia...");
    connect.close();
    log.debug("Harmonia connection closed, go to bed");
  }

  /**
   * What tells this hypervisor from another: its host name and the host UUID from its capabilities,
   * together. Neither is enough alone — plenty of boards ship the same placeholder SMBIOS UUID, and
   * two hosts can share a default host name — but the pair is what one machine answers whichever
   * address it was reached by.
   */
  public String hostIdentity() throws LibvirtException {
    return connect.getHostName() + "/" + XmlUtil.hostUuid(connect.getCapabilities());
  }

  /**
   * Refuses two groups that reached the same hypervisor, even if they share a display label.
   *
   * <p>The inventory check compares {@code host:port} as written, so {@code 192.0.2.10} and {@code
   * hv01.lan} pass it while naming one machine. Deletion is scoped to the host, so each group would
   * delete the other's VMs as absent from the inventory. Only the connected hosts can say whether
   * they are the same one.
   */
  public static void refuseSharedHypervisors(List<Harmonia> groups) throws LibvirtException {
    Map<String, String> seen = new LinkedHashMap<>();
    for (Harmonia h : groups) {
      String identity = h.hostIdentity();
      String other = seen.putIfAbsent(identity, h.group);
      if (other != null)
        throw new IllegalArgumentException(
            "Groups '"
                + other
                + "' and '"
                + h.group
                + "' reach the same hypervisor ("
                + identity
                + "); each would delete the other's VMs. Merge them into one group.");
    }
  }

  public Plan plan(Map<String, Server> servers, boolean deleteDisable) throws LibvirtException {
    return plan(servers, deleteDisable, false);
  }

  public Plan plan(Map<String, Server> servers, boolean deleteDisable, boolean purgeDisks)
      throws LibvirtException {
    this.actual = withDiskCapacities(domainOps.readActualState());
    this.plan = new Plan(this.actual, servers, deleteDisable, purgeDisks);
    return this.plan;
  }

  /**
   * Fills in the size of every disk of every managed domain, before the plan is built.
   *
   * <p>A volume's capacity is the one disk fact the domain XML does not carry, and the plan needs
   * it to tell a disk that matches the inventory from one that has to grow. It is attached to the
   * snapshot here rather than looked up later so that {@link Plan} keeps deciding everything about
   * a domain from one value, the way it does for vCPU, RAM, power and autostart — a second source
   * of "what should change" is exactly what the plan's own comments warn against.
   *
   * <p>The price is one volume lookup per disk of a managed domain, per run. Unmanaged domains are
   * skipped: they are never touched, so their sizes are nobody's business. A lookup that fails
   * leaves the disk at {@link DomainState#CAPACITY_UNKNOWN}, and an unknown size is never acted on.
   */
  private List<DomainState> withDiskCapacities(List<DomainState> domains) {
    List<DomainState> filled = new ArrayList<>(domains.size());
    for (DomainState d : domains) {
      if (!d.managed() || d.disks().isEmpty()) {
        filled.add(d);
        continue;
      }
      List<DomainState.Disk> disks = new ArrayList<>(d.disks().size());
      for (DomainState.Disk disk : d.disks()) {
        OptionalLong capacity =
            disk.path() == null ? OptionalLong.empty() : storageOps.capacityGiB(disk.path());
        disks.add(capacity.isPresent() ? disk.withCapacity(capacity.getAsLong()) : disk);
      }
      filled.add(d.withDisks(disks));
    }
    return List.copyOf(filled);
  }

  /**
   * Checks what the plan needs from the host before anything is applied.
   *
   * <p>Nothing is cloned or defined for an adoption or a delete, so only the creations and the
   * updates that add a disk are checked, and a group with neither costs no calls at all. Pools,
   * images and networks are looked up once per distinct value, not once per VM.
   *
   * <p>A pool is looked up for its own sake even when a base image is checked in it, because the
   * pool's directory is what the volume-ownership check compares paths against. That is one extra
   * read-only lookup per pool, and it buys the one check that stands between a typo and two domains
   * writing into the same disk image.
   */
  public Preflight preflight() {
    return new HarmoniaPreflight(group, plan, actual, storageOps, networkOps).preflight();
  }

  /** Checks adoption candidates against reserved sandbox names, metadata and disks. */
  public Preflight joinPreflight() {
    return new HarmoniaPreflight(group, plan, actual, storageOps, networkOps).joinPreflight();
  }

  /** Inventory VMs whose initialization never finished; each one makes the run incomplete. */
  public List<String> pendingInit() {
    return this.plan == null ? List.of() : List.copyOf(this.plan.getPendingInit().keySet());
  }

  /** Inventory servers whose name an unmanaged domain holds; each one makes the run incomplete. */
  public List<String> unjoined() {
    return this.plan == null ? List.of() : List.copyOf(this.plan.getToAdopt().keySet());
  }

  public void join(int parallel) {
    if (this.plan == null) {
      log.debug("[ {} ] nothing to join (no plan)", group);
      return;
    }
    if (this.plan.getUnmanaged().isEmpty()) {
      log.debug("[ {} ] nothing to join", group);
      return;
    }

    Report report = new Report();
    phases.phase("join", this.plan.getToAdopt().values(), this::joinOne, report, parallel);
    report.print(group);
    failures += report.skipped();
  }

  private void joinOne(Server s, Report report) {
    // An adopted VM's volumes were not created by Mnemosyne: none are recorded as its own.
    String metadata =
        s.buildMnemosyneMetadataXml(List.of(), List.of(), InitMarker.adopted(Instant.now()));
    if (domainOps.joinDomain(s.getName(), metadata)) report.add("join", "+", s.getId(), "");
    else {
      log.debug("[ {} ] join failed for '{}'", group, s.getId());
      report.skip(s.getId(), "join failed (run with -v for details)");
    }
  }

  /**
   * Applies the plan to the host: everything to delete, then everything to update, then everything
   * to create, and within each of those three up to {@code parallel} VMs at a time.
   *
   * <p>The order of the phases is the contract and does not bend for concurrency — a name freed by
   * a delete has to be free before a create asks for it, and a disk added by an update has to be
   * there before the guest is told to boot. So each phase is finished, and its results folded into
   * the report, before the next one starts. Within a phase the entries are independent: the plan
   * has already made every one of them about a different domain, and preflight has already refused
   * the case where two of them want the same volume.
   *
   * <p>A failure belongs to the VM it happened on and to nothing else: every entry is attempted,
   * the ones that fail are reported as skipped, and the run carries on. That holds whatever the
   * failure is. libvirt refusing a call is the expected kind; a template that cannot be rendered is
   * the other, and it arrives as an unchecked exception from deep inside the builders. Catching
   * only {@link LibvirtException} let that second kind escape the loop and take the whole run with
   * it — the VMs already created went unreported, their seeds were never served because the
   * cloud-init server was stopped on the way out, and a guest that had booted without one could
   * never be configured again, because the next run finds the domain healthy and starts an existing
   * VM without a seed.
   *
   * <p>The report is printed from a {@code finally} block for the same reason: whatever stops the
   * run, what was already applied to the host is what gets printed.
   */
  public void reconcile(int parallel) {
    if (this.plan == null) {
      log.debug("[ {} ] nothing to reconcile (no plan)", group);
      return;
    }
    Report report = new Report();
    try {
      phases.phase("delete", plan.getToDelete().entrySet(), this::deleteOne, report, parallel);
      phases.phase("update", plan.getToUpdate().values(), update::updateOne, report, parallel);
      phases.phase("create", plan.getToCreate().values(), create::createOne, report, parallel);
    } finally {
      report.print(group);
      failures += report.skipped();
    }
  }

  // Reconcile methods
  private void deleteOne(Map.Entry<String, List<String>> entry, Report report) {
    String name = entry.getKey();
    List<String> diskPaths = entry.getValue();
    try {
      domainOps.destroyDomain(name);
      domainOps.undefineDomain(name);
      storageOps.deleteVolumes(diskPaths, name);
      List<String> kept = plan.getKept().get(name);
      report.add("delete", "-", name, diskPaths.isEmpty() && kept.isEmpty() ? "no disks" : "");
      report.sub(diskPaths);
      report.sub(kept);
    } catch (LibvirtException | RuntimeException e) {
      log.debug("[ {} ] delete failed for '{}'", group, name, e);
      report.skip(name, "delete failed: " + cause(e));
    }
  }

  /**
   * Shuts down the VMs that were booted only to let cloud-init configure them. Runs after the
   * phone_home wait, so the host still matches the inventory when the run ends — a cloud-init
   * timeout does not keep a launch:false VM running.
   */
  public void settle(int parallel) {
    Report report = new Report();
    // Worth applying side by side more than anything else here: a guest that ignores the shutdown
    // request is waited on for a full minute before it is destroyed, and done one after another
    // that minute is paid once per VM.
    phases.phase("stop", pendingStops(), this::settleOne, report, parallel);
    report.print(group);
    failures += report.skipped();
  }

  private void settleOne(Server s, Report report) {
    // Read before the shutdown, because the answer is about the boot that is ending here.
    boolean initialized = CloudInitServer.initialized(s.getInit().token());
    try {
      domainOps.shutdownDomain(s.getName());
      // The VM is stopped either way - it must not stay up against the inventory - but the
      // word for it is not the same. A guest that never phoned home was booted and nothing
      // more, and "initialized" would be a lie in the one case where it matters.
      report.add("stop", "-", s.getId(), initialized ? "initialized" : "cloud-init did not finish");
    } catch (LibvirtException | RuntimeException e) {
      log.debug("[ {} ] shutdown failed for '{}'", group, s.getId(), e);
      report.skip(s.getId(), "shutdown failed: " + cause(e));
    }
  }

  /**
   * The VMs {@link HarmoniaCreate#createOne} booted for cloud-init and owes a shutdown, in the
   * plan's order.
   */
  private List<Server> pendingStops() {
    if (this.plan == null || toSettle.isEmpty()) return List.of();
    return plan.getToCreate().values().stream().filter(s -> toSettle.contains(s.getId())).toList();
  }

  public boolean hasPendingStop() {
    return !toSettle.isEmpty();
  }

  /** The entries this group reported as skipped, over the whole run. */
  public int failures() {
    return failures;
  }

  static String cause(Throwable e) {
    String msg = e.getMessage();
    return (msg == null || msg.isBlank()) ? e.getClass().getSimpleName() : msg.trim();
  }
}
