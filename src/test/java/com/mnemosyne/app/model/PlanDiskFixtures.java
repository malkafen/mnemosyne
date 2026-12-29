package com.mnemosyne.app.model;

import static com.mnemosyne.app.testutil.TestData.runningDomain;

final class PlanDiskFixtures {
  private PlanDiskFixtures() {}

  static final String IMAGES = "/var/lib/libvirt/images/";
  static final String SB = "sb-0123456789abcdef0123456789abcdef";

  static DomainState sandbox(String name, DomainState.Disk... disks) {
    return runningDomain(name, 2, 2048, disks).metadata(null, null, Sandbox.MANAGED_BY).build();
  }

  static DomainState managed(String id, String name, int cpu, DomainState.Disk... disks) {
    return runningDomain(name, cpu, 2048, disks).metadata(id, "1", "mnemosyne").build();
  }

  static DomainState.Disk disk(String target, String volName) {
    return new DomainState.Disk(target, IMAGES + volName, null);
  }
}
