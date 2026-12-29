package com.mnemosyne.app.libvirt;

import com.mnemosyne.app.model.Templates;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

final class VolumeOwnershipXml {

  private VolumeOwnershipXml() {}

  static Templates fixtures() {
    Templates t = new Templates();
    t.setServerTmpl(VolumeOwnershipXml.class.getResource("/server-template.xml").getPath());
    t.setVolTmpl(VolumeOwnershipXml.class.getResource("/volume.xml").getPath());
    t.setMetaDataTmpl(VolumeOwnershipXml.class.getResource("/meta-data.yml").getPath());
    t.setUserDataTmpl(VolumeOwnershipXml.class.getResource("/user-data.yml").getPath());
    t.setNetworkConfigTmpl(VolumeOwnershipXml.class.getResource("/network-config.yml").getPath());
    return t;
  }

  /** Templates whose domain XML cannot be built: the failure comes after the volumes exist. */
  static Templates withoutInterface(Path tmp) throws IOException {
    String xml = Files.readString(Path.of(fixtures().getServerTmpl()), StandardCharsets.UTF_8);
    String stripped =
        xml.replaceAll("(?s)<!--.*?-->", "").replaceAll("(?s)<interface.*?</interface>", "");
    Path copy = tmp.resolve("server-no-interface.xml");
    Files.writeString(copy, stripped, StandardCharsets.UTF_8);
    Templates t = fixtures();
    t.setServerTmpl(copy.toString());
    return t;
  }

  /** A shut-down managed VM with only its root disk, and whatever {@code <mnem:disks>} records. */
  static String managedDomainXml(String recorded) {
    return """
        <domain type='kvm'>
          <name>qa-a</name>
          <metadata>
            <mnem:mnemosyne xmlns:mnem="https://mnemosyne.dev/schema/v1">
              <mnem:managedBy>mnemosyne</mnem:managedBy>
              <mnem:serverId>qa-a</mnem:serverId>
              <mnem:specVersion>1</mnem:specVersion>
              <mnem:disks>%s</mnem:disks>
              <mnem:init state='finished' token='t' created='2026-09-25T10:00:00Z'/>
            </mnem:mnemosyne>
          </metadata>
          <memory unit='KiB'>1048576</memory>
          <vcpu placement='static'>2</vcpu>
          <devices>
            <disk type='file' device='disk'>
              <source file='/var/lib/libvirt/images/qa-a.qcow2'/>
              <target dev='vda' bus='virtio'/>
            </disk>
          </devices>
        </domain>
        """
        .formatted(recorded);
  }
}
