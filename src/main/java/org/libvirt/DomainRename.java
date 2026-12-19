package org.libvirt;

import com.sun.jna.Library;
import com.sun.jna.Native;
import org.libvirt.jna.DomainPointer;

/** Exposes virDomainRename on the domain handle held by libvirt-java 0.5.4. */
public final class DomainRename {
  private DomainRename() {}

  private interface Binding extends Library {
    Binding INSTANCE = Native.load("virt", Binding.class);

    int virDomainRename(DomainPointer domain, String name, int flags);
  }

  /** Renames an inactive persistent domain using libvirt's existing connection. */
  public static void rename(Domain domain, String name) throws LibvirtException {
    ErrorHandler.processError(Binding.INSTANCE.virDomainRename(domain.vdp, name, 0));
  }
}
