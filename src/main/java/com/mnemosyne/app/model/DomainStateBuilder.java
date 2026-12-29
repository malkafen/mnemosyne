package com.mnemosyne.app.model;

import com.mnemosyne.app.model.DomainState.Disk;
import java.util.List;

/**
 * Builds a snapshot without a CPU mode or UUID. By default the domain is inactive, has no
 * autostart, metadata or disks, and is assumed to have finished initialization.
 */
public final class DomainStateBuilder {
  private final String name;
  private final int cpu;
  private final long ram;
  private String serverId;
  private String specVersion;
  private String managedBy;
  private List<Disk> disks = List.of();
  private boolean active;
  private boolean autostart;
  private List<String> detachedOwned = List.of();
  private List<String> reusedPaths = List.of();
  private InitMarker init = InitMarker.ASSUMED_FINISHED;

  DomainStateBuilder(String name, int cpu, long ram) {
    this.name = name;
    this.cpu = cpu;
    this.ram = ram;
  }

  /** Sets the inventory identity and manager recorded in the domain metadata. */
  public DomainStateBuilder metadata(String serverId, String specVersion, String managedBy) {
    this.serverId = serverId;
    this.specVersion = specVersion;
    this.managedBy = managedBy;
    return this;
  }

  /** Sets the attached disks in domain XML order, root disk first. */
  public DomainStateBuilder disks(List<Disk> disks) {
    this.disks = disks;
    return this;
  }

  /** Sets the power state and autostart flag reported by libvirt. */
  public DomainStateBuilder runtime(boolean active, boolean autostart) {
    this.active = active;
    this.autostart = autostart;
    return this;
  }

  /** Records volumes created by Mnemosyne that are no longer attached. */
  public DomainStateBuilder detachedOwned(List<String> paths) {
    detachedOwned = paths;
    return this;
  }

  /** Records volumes Mnemosyne reused, including any since detached. */
  public DomainStateBuilder reusedPaths(List<String> paths) {
    reusedPaths = paths;
    return this;
  }

  /** Sets the observed marker. Pass null for a domain with no marker. */
  public DomainStateBuilder init(InitMarker init) {
    this.init = init;
    return this;
  }

  /** Returns a snapshot that retains the supplied lists. */
  public DomainState build() {
    return new DomainState(
        name,
        cpu,
        null,
        ram,
        serverId,
        specVersion,
        managedBy,
        disks,
        active,
        autostart,
        detachedOwned,
        reusedPaths,
        init,
        null);
  }
}
