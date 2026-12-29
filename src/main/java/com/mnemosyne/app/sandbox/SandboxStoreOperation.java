package com.mnemosyne.app.sandbox;

import org.libvirt.Domain;
import org.libvirt.StoragePool;
import org.libvirt.StorageVol;

final class SandboxStoreOperation {
  private final SandboxStore store;
  private final Domain domain;
  private final Lease lease;
  private final SandboxStore.Action action;
  private final boolean destroy;

  SandboxStoreOperation(
      SandboxStore store, Domain domain, Lease lease, SandboxStore.Action action, boolean destroy) {
    this.store = store;
    this.domain = domain;
    this.lease = lease;
    this.action = action;
    this.destroy = destroy;
  }

  void run() throws Exception {
    var storage = store.connection().storagePoolLookupByName(store.pool());
    try {
      withRoot(storage);
    } finally {
      storage.free();
    }
  }

  private void withRoot(StoragePool storage) throws Exception {
    var root = storage.storageVolLookupByName(lease.root());
    try {
      withSeed(storage, root);
    } finally {
      root.free();
    }
  }

  private void withSeed(StoragePool storage, StorageVol root) throws Exception {
    var seed = storage.storageVolLookupByName(lease.seed());
    try {
      operate(root, seed);
    } finally {
      seed.free();
    }
  }

  private void operate(StorageVol root, StorageVol seed) throws Exception {
    String rootPath = path(root, lease.root()), seedPath = path(seed, lease.seed());
    SandboxStoreXml.verifyDomain(
        SandboxStoreXml.read(domain, Domain.XMLFlags.INACTIVE),
        lease,
        store.network(),
        rootPath,
        seedPath);
    if (domain.isActive() == 1)
      SandboxStoreXml.verifyDomain(
          SandboxStoreXml.read(domain, 0), lease, store.network(), rootPath, seedPath);
    store.exclusive(lease, false);
    if (!destroy) {
      action.run(domain);
      return;
    }
    destroy(root, seed, rootPath, seedPath);
  }

  private void destroy(StorageVol root, StorageVol seed, String rootPath, String seedPath)
      throws Exception {
    if (domain.snapshotNum() != 0) Snapshots.clear(domain, lease);
    if (domain.isActive() == 1) domain.destroy();
    SandboxStoreXml.verifyDomain(
        SandboxStoreXml.read(domain, Domain.XMLFlags.INACTIVE),
        lease,
        store.network(),
        rootPath,
        seedPath);
    if (domain.isActive() != 0) throw new IllegalStateException("Sandbox is still active");
    domain.undefine();
    store.exclusive(lease, true);
    root.delete(0);
    seed.delete(0);
  }

  private static String path(StorageVol volume, String name) throws Exception {
    String path = volume.getPath();
    if (!name.equals(volume.getName()) || !path.startsWith("/") || !path.endsWith("/" + name))
      throw new IllegalStateException("Unexpected sandbox volume");
    return path;
  }
}
