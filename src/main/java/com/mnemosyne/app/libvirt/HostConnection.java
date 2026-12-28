package com.mnemosyne.app.libvirt;

import org.libvirt.Connect;
import org.libvirt.LibvirtException;
import org.libvirt.jna.Libvirt;

/** Provides libvirt operations that need flags missing from the Java convenience methods. */
public final class HostConnection extends Connect {
  private static final int EXPAND_FEATURES = 1;

  HostConnection(String uri) throws LibvirtException {
    super(uri);
  }

  /** Expands one host CPU on this connection, or returns null if the driver cannot expand it. */
  public String expandCpu(String cpuXml) {
    var result =
        Libvirt.INSTANCE.virConnectBaselineCPU(vcp, new String[] {cpuXml}, 1, EXPAND_FEATURES);
    return result == null ? null : result.toString();
  }
}
