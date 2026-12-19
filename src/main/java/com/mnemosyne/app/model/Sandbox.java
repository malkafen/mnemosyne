package com.mnemosyne.app.model;

import java.util.regex.Pattern;

/**
 * The namespace of the temporary lab VMs: domains whose metadata says {@code
 * <mnem:managedBy>mnemosyne-sandbox</mnem:managedBy>}, named {@code sb-<32 hex>}, with the volumes
 * {@code sb-<32 hex>.qcow2} and {@code sb-<32 hex>-seed.iso}.
 *
 * <p>The inventory must never create, rename into or adopt such a name, and never reuse or purge
 * such a volume: a sandbox VM is not Mnemosyne's to manage, and taking over its name or its disk
 * would hand a lab VM's data to an inventory VM or delete it with one.
 */
public final class Sandbox {

  /** The {@code managedBy} value of a sandbox VM. */
  public static final String MANAGED_BY = "mnemosyne-sandbox";

  private static final Pattern NAME = Pattern.compile("sb-[0-9a-f]{32}");
  private static final Pattern VOLUME = Pattern.compile("sb-[0-9a-f]{32}(\\.qcow2|-seed\\.iso)");

  private Sandbox() {}

  /** Whether a domain name is reserved for sandbox VMs. */
  public static boolean reservedName(String name) {
    return name != null && NAME.matcher(name).matches();
  }

  /** Whether a volume name, without its directory, is reserved for sandbox VMs. */
  public static boolean reservedVolume(String volName) {
    return volName != null && VOLUME.matcher(volName).matches();
  }
}
