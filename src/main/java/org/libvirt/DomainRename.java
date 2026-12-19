package org.libvirt;

import com.sun.jna.Function;
import com.sun.jna.NativeLibrary;

/** Exposes virDomainRename on the domain handle held by libvirt-java 0.5.4. */
public final class DomainRename {
  private final Function rename;

  private DomainRename(Function rename) {
    this.rename = rename;
  }

  /** Resolves the native entry point before an active guest is asked to shut down. */
  public static DomainRename prepare() {
    try {
      return new DomainRename(NativeLibrary.getInstance("virt").getFunction("virDomainRename"));
    } catch (UnsatisfiedLinkError e) {
      throw new IllegalStateException("The libvirt client does not provide virDomainRename", e);
    }
  }

  /** Renames an inactive persistent domain using libvirt's existing connection. */
  public void apply(Domain domain, String name) throws LibvirtException {
    ErrorHandler.processError(rename.invokeInt(new Object[] {domain.vdp.getPointer(), name, 0}));
  }
}
