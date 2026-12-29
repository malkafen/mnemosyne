package com.mnemosyne.app.libvirt;

import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.utils.XmlUtil;
import org.libvirt.Domain;
import org.libvirt.DomainRename;
import org.libvirt.LibvirtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

record DomainRenamer(Domain domain, DomainState planned, DomainOps pinned) {
  private static final Logger log = LoggerFactory.getLogger(DomainOps.class);

  void rename(String target, boolean launch, DomainOps.OfflineUpdate update)
      throws LibvirtException {
    String currentName = planned.name();
    boolean running = checkPowerState(currentName);
    verifyConfig();
    DomainRename rename = DomainRename.prepare();
    if (running)
      DomainLifecycle.shutdownForRename(domain, currentName, DomainLifecycle.SHUTDOWN_TIMEOUT_MS);
    try {
      if (running) verifyConfig();
      rename.apply(domain, target);
      currentName = target;
      update.apply(pinned);
    } catch (LibvirtException | RuntimeException failure) {
      if (running && launch) restartAfterFailure(currentName, failure);
      throw failure;
    }
    if (launch) pinned.startDomain(target);
  }

  private boolean checkPowerState(String name) throws LibvirtException {
    if (domain.isPersistent() != 1)
      throw new IllegalStateException("Cannot rename transient domain '" + name + "'");
    boolean running = domain.isActive() == 1;
    if (running && !planned.active())
      throw new IllegalStateException(
          "Domain '" + name + "' has started since planning - run --plan again");
    return running;
  }

  private void verifyConfig() throws LibvirtException {
    DomainState current =
        XmlUtil.getShortState(domain.getXMLDesc(Domain.XMLFlags.INACTIVE))
            .withRuntime(planned.active(), domain.getAutostart());
    // Capacities come from the storage pool and are absent from the persistent domain XML.
    DomainState xmlSnapshot =
        planned.withDisks(
            planned.disks().stream()
                .map(d -> d.withCapacity(DomainState.CAPACITY_UNKNOWN))
                .toList());
    if (!current.equals(xmlSnapshot))
      throw new IllegalStateException(
          "Configuration of '" + planned.name() + "' changed - run --plan again");
  }

  private void restartAfterFailure(String name, Exception failure) {
    try {
      pinned.startDomain(name);
    } catch (LibvirtException | RuntimeException restartFailure) {
      failure.addSuppressed(restartFailure);
      log.error("Could not restart VM {}: {}", planned.uuid(), restartFailure.getMessage());
    }
  }
}
