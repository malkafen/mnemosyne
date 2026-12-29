package com.mnemosyne.app.libvirt;

import com.mnemosyne.app.http.CloudInitServer;
import com.mnemosyne.app.libvirt.DomainOps.DomainSpec;
import com.mnemosyne.app.libvirt.StorageOps.Provisioned;
import com.mnemosyne.app.libvirt.StorageOps.VolumeSpec;
import com.mnemosyne.app.model.ExtraDisk;
import com.mnemosyne.app.model.InitMarker;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.output.Report;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.libvirt.LibvirtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Creates domains and their volumes and records guest initialization. */
final class HarmoniaCreate {

  private static final Logger log = LoggerFactory.getLogger(Harmonia.class);

  private final String group;
  private final DomainOps domainOps;
  private final StorageOps storageOps;
  private final Set<String> toSettle;

  HarmoniaCreate(String group, DomainOps domainOps, StorageOps storageOps, Set<String> toSettle) {
    this.group = group;
    this.domainOps = domainOps;
    this.storageOps = storageOps;
    this.toSettle = toSettle;
  }

  void createOne(Server s, Report report) {
    // The volumes this attempt created, as opposed to found: the only ones a failure may take back.
    List<String> created = new ArrayList<>();
    try {
      VolumeSpec volSpec =
          new VolumeSpec(
              s.getVolName(), s.getPool(), s.buildVolumeXml(), s.getVolLookup(), s.getDisk());
      // A fresh marker, with a fresh token, for every attempt: the domain is defined with it
      // already pending, and the token is how its phone_home is told from anybody else's.
      s.setInit(InitMarker.pending(Instant.now()));
      Provisioned root = storageOps.provisionVolume(volSpec);
      s.setVolPath(root.path());
      List<String> diskLines = new ArrayList<>();
      if (root.reused()) {
        s.getReusedVolPaths().add(root.path());
        diskLines.add(String.format("root %s (%s)", root.path(), HarmoniaDiskOps.REUSED_NOTE));
      } else {
        created.add(root.path());
      }
      // Every disk must exist before the domain XML is built: the XML points at their paths.
      diskLines.addAll(createExtraVolumes(s, created));
      // A new VM always boots once so cloud-init can configure it; launch:false is honoured
      // afterwards, in settle().
      DomainSpec domainSpec =
          new DomainSpec(s.getName(), s.buildServerXml(), true, s.getAutostart());
      CloudInitServer.register(s.buildSeed(), () -> confirmInit(s));
      domainOps.setupDomain(domainSpec);
      if (!s.isLaunch()) toSettle.add(s.getId());
      report.add("create", "+", s.getId(), s.isLaunch() ? "" : "off after init");
      report.sub(diskLines);
    } catch (LibvirtException | RuntimeException e) {
      log.debug("[ {} ] create failed for '{}'", group, s.getId(), e);
      // Whatever went wrong, this VM is not coming up in this run, and a seed left registered
      // for it would hold waitForCloudInit for the full timeout and then report a VM that does
      // not exist. Unregistering a name that was never registered costs nothing.
      if (s.getInit() != null) CloudInitServer.unregister(s.getInit().token());
      report.skip(s.getId(), "create failed: " + HarmoniaPhase.cause(e));
      report.sub(rollback(s.getName(), created));
    }
  }

  /**
   * Records that the guest phoned home: {@code <mnem:init state='finished'>}, written the moment it
   * does rather than after the wait, so a run interrupted in between does not leave a configured VM
   * marked pending. Called on a cloud-init server thread, possibly more than once for one guest.
   *
   * <p>The whole metadata element is rewritten from what the VM was created with in this run —
   * nothing else changes it in the meantime, since a VM being created is not also being updated.
   */
  private void confirmInit(Server s) throws LibvirtException {
    synchronized (s) {
      InitMarker finished = s.getInit().finish(Instant.now());
      domainOps.writeMetadata(
          s.getName(),
          s.buildMnemosyneMetadataXml(
              s.ownedPaths(), List.copyOf(s.getReusedVolPaths()), finished));
      s.setInit(finished);
    }
  }

  /**
   * Deletes the volumes a failed creation made, and returns what the report says about them.
   *
   * <p>Only volumes this attempt created are touched; a reused one was never in {@code created}.
   * Nothing is deleted while a domain of that name is defined, or when that cannot be told: the
   * volumes may be under it. What is left is named, so the operator can decide — a run killed
   * between creating a volume and defining the domain leaves the same kind of volume behind, and
   * the next run can only find it and reuse it.
   */
  private List<String> rollback(String name, List<String> created) {
    if (created.isEmpty()) return List.of();
    List<String> kept = created;
    try {
      if (domainOps.isDefined(name)) {
        log.debug("[ {} ] domain '{}' is still defined, its volumes are kept", group, name);
      } else {
        kept = storageOps.tryDeleteVolumes(created, name).failedPaths();
      }
    } catch (LibvirtException | RuntimeException e) {
      log.debug("[ {} ] rollback of the volumes of '{}' failed", group, name, e);
    }
    List<String> lines = new ArrayList<>();
    for (String path : created) {
      String outcome = kept.contains(path) ? "left in the pool: delete it by hand" : "deleted";
      lines.add(path + " - created by this attempt, " + outcome);
    }
    return lines;
  }

  /**
   * Creates the blank volumes of a new VM and hands their paths to the server, so {@code
   * buildServerXml} can point the domain's disks at them. The paths of the volumes it actually
   * created are added to {@code created}, one by one, so a failure halfway knows what it made.
   *
   * <p>A volume already in the pool under the expected name is reused and reported, never replaced,
   * and recorded as reused. For the root disk that may be a retried creation; for a data disk it
   * can be the previous life of a VM with the same name, which is exactly why Mnemosyne does not
   * delete it to get a blank one — and does not take it for its own either.
   */
  private List<String> createExtraVolumes(Server s, List<String> created) throws LibvirtException {
    if (s.getExtraDisks().isEmpty()) return List.of();

    Map<String, String> paths = new LinkedHashMap<>();
    List<String> lines = new ArrayList<>();
    for (ExtraDisk disk : s.getExtraDisks()) {
      Provisioned volume =
          storageOps.provisionBlankVolume(
              VolumeSpec.blank(
                  disk.volName(s.getName()), disk.getPool(), s.buildExtraVolumeXml(disk)));
      if (volume.reused()) s.getReusedVolPaths().add(volume.path());
      else created.add(volume.path());
      paths.put(disk.getName(), volume.path());
      lines.add(
          String.format(
              "%s %dG in pool '%s'%s",
              disk.getName(),
              disk.getSize(),
              disk.getPool(),
              volume.reused() ? " (" + HarmoniaDiskOps.REUSED_NOTE + ")" : ""));
    }
    s.setExtraVolPaths(paths);
    return lines;
  }
}
