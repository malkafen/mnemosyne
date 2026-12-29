package com.mnemosyne.app.libvirt;

import com.mnemosyne.app.libvirt.DomainOps.DomainSpec;
import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.utils.XmlUtil;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

record DomainLifecycle(Connect connect, DomainState planned) {
  private static final Logger log = LoggerFactory.getLogger(DomainOps.class);

  /** How long a guest is given to shut down on its own before it is destroyed. */
  static final long SHUTDOWN_TIMEOUT_MS = 60_000L;

  private static final long SHUTDOWN_POLL_MS = 2000L;

  Domain lookupForUpdate(String name) throws LibvirtException {
    if (planned == null) return connect.domainLookupByName(name);
    Domain domain = connect.domainLookupByUUIDString(planned.uuid());
    try {
      DomainState state = XmlUtil.getShortState(domain.getXMLDesc(Domain.XMLFlags.INACTIVE));
      if (!name.equals(state.name())
          || !state.managed()
          || !planned.serverId().equals(state.serverId())
          || !Objects.equals(planned.init(), state.init()))
        throw new IllegalStateException(
            "Identity or initialization of '" + name + "' changed - run --plan again");
      return domain;
    } catch (RuntimeException | LibvirtException e) {
      freeDomainQuietly(domain);
      throw e;
    }
  }

  Domain defineDomain(DomainSpec spec) throws LibvirtException {
    try {
      log.trace("Domain XML for server '{}': {}", spec.name(), spec.domainXml());
      Domain d = connect.domainDefineXML(spec.domainXml());
      return d;
    } catch (LibvirtException e) {
      log.debug(
          "Libvirt operation failed when define for server '{}' (code: {})",
          spec.name(),
          e.getError() != null ? e.getError().getCode() : "unknown",
          e);
      throw e;
    }
  }

  static void createDomain(Domain d, String name) throws LibvirtException {
    try {
      log.debug("Creating domain '{}'...", name);
      d.create();
      log.debug("Domain '{}' has been started successfully.", name);
    } catch (LibvirtException e) {
      log.debug("Failed to create domain '{}': {}.", name, e.getMessage(), e);
      throw e;
    }
  }

  static void setAutostart(Domain d, String name, boolean autostart) throws LibvirtException {
    try {
      log.debug("Domain '{}': setting autostart to {}", name, autostart);
      d.setAutostart(autostart);
    } catch (LibvirtException e) {
      log.debug("Failed to set autostart for domain '{}'", name, e);
      throw e;
    }
  }

  static void shutdownForRename(Domain domain, String name, long timeoutMs)
      throws LibvirtException {
    if (!requestShutdown(domain, name, timeoutMs))
      throw new IllegalStateException(
          "Timed out waiting for '"
              + name
              + "' to shut down - rename cancelled. The guest may still shut down later; check its power state before retrying");
  }

  static boolean requestShutdown(Domain d, String name, long timeoutMs) throws LibvirtException {
    try {
      if (d.isActive() == 0) return true;
      log.debug("Domain '{}': requesting shutdown...", name);
      d.shutdown();
      long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
      while (d.isActive() == 1) {
        if (System.nanoTime() >= deadline) return false;
        Thread.sleep(SHUTDOWN_POLL_MS);
      }
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(
          "Interrupted while waiting for '" + name + "' to shut down", e);
    }
  }

  static void freeDomainQuietly(Domain d) {
    try {
      d.free();
    } catch (LibvirtException e) {
      log.debug("Failed to free domain handle (domain cleanup); ignoring", e);
    }
  }
}
