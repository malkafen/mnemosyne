package com.mnemosyne.app.libvirt;

import com.mnemosyne.app.model.CpuMode;
import com.mnemosyne.app.model.Plan;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.output.Report;
import java.util.ArrayList;
import java.util.List;
import org.libvirt.LibvirtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Applies planned changes to existing domains. */
final class HarmoniaUpdate {

  private static final Logger log = LoggerFactory.getLogger(Harmonia.class);

  private final String group;
  private final DomainOps domainOps;
  private final HarmoniaDiskOps diskOps;

  HarmoniaUpdate(String group, DomainOps domainOps, HarmoniaDiskOps diskOps) {
    this.group = group;
    this.domainOps = domainOps;
    this.diskOps = diskOps;
  }

  void updateOne(Plan.Update u, Report report) {
    Server s = u.server();
    String name = u.actual().name();
    try {
      List<String> diskLines = new ArrayList<>();
      if (u.nameChanged()) {
        if (u.growChanged())
          throw new IllegalStateException(HarmoniaPreflight.RENAME_WITH_DISK_GROWTH);
        domainOps.renameDomain(
            u.actual(),
            s.getName(),
            s.isLaunch(),
            pinned -> applySettings(u, pinned, s.getName(), false, diskLines));
      } else {
        applySettings(u, domainOps, name, u.actual().active(), diskLines);
        if (u.powerChanged()) applyPower(name, s.isLaunch());
      }
      report.add("update", "~", s.getId(), u.diff() + restartNote(u));
      report.sub(diskLines);
    } catch (LibvirtException | RuntimeException e) {
      log.debug("[ {} ] update failed for '{}'", group, s.getId(), e);
      report.skip(s.getId(), "update failed: " + HarmoniaPhase.cause(e));
    }
  }

  private void applyPower(String name, boolean launch) throws LibvirtException {
    if (launch) domainOps.startDomain(name);
    else domainOps.shutdownDomain(name);
  }

  private void applySettings(
      Plan.Update u, DomainOps ops, String name, boolean live, List<String> diskLines)
      throws LibvirtException {
    diskLines.addAll(diskOps.attachDisks(u, ops, name, live));
    diskLines.addAll(diskOps.growDisks(u, ops, name, live));
    if (u.cpuChanged()) ops.updateCpu(name, u.server().getCpu());
    Long ram = u.ramChanged() ? u.server().getRam() : null;
    CpuMode cpuMode = u.cpuModeChanged() ? u.server().getCpuMode() : null;
    if (ram != null || cpuMode != null) ops.updateBootConfig(name, ram, cpuMode);
    if (u.autostartChanged()) ops.updateAutostart(name, u.server().getAutostart());
  }

  /**
   * CPU settings and RAM are written to the persistent config only. The note is dropped when the
   * domain is shut down in the same pass, because the new values are then already in effect on its
   * next boot.
   */
  private static String restartNote(Plan.Update u) {
    boolean staysUp = !u.nameChanged() && u.actual().active() && u.server().isLaunch();
    return (u.cpuChanged() || u.cpuModeChanged() || u.ramChanged()) && staysUp
        ? ", applies after restart"
        : "";
  }
}
