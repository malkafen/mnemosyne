package com.mnemosyne.app.libvirt;

import static org.mockito.Mockito.*;

import com.mnemosyne.app.http.CloudInitServer;
import com.mnemosyne.app.model.ExtraDisk;
import com.mnemosyne.app.model.Plan;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.model.Templates;
import com.mnemosyne.app.utils.XmlUtil;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.Error;
import org.libvirt.LibvirtException;
import org.libvirt.StoragePool;
import org.libvirt.StorageVol;
import org.libvirt.StorageVolInfo;

abstract class HarmoniaTestHost {
  static final long GIB = 1L << 30;
  static final String IMAGES = "/images/";
  static final String BASE = "base.qcow2";

  final Connect connect = mock(Connect.class);
  final StoragePool pool = mock(StoragePool.class);
  final Harmonia harmonia = new Harmonia("test", connect);
  private final List<Domain> domains = new ArrayList<>();
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final PrintStream stdout = System.out;

  @BeforeEach
  void prepareHost() throws LibvirtException {
    System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
    CloudInitServer.clear();
    when(connect.listAllDomains(0)).thenAnswer(call -> domains.toArray(Domain[]::new));
    when(connect.storagePoolLookupByName("default")).thenReturn(pool);
  }

  @AfterEach
  void cleanUp() {
    System.setOut(stdout);
    CloudInitServer.clear();
  }

  String report() {
    return out.toString(StandardCharsets.UTF_8);
  }

  Plan plan(Server... servers) throws LibvirtException {
    Map<String, Server> inventory = new LinkedHashMap<>();
    for (Server s : servers) inventory.put(s.getId(), s);
    return harmonia.plan(inventory, false);
  }

  static Server server(String id, ExtraDisk... extras) {
    Templates t = new Templates();
    t.setServerTmpl(HarmoniaTestHost.class.getResource("/server-template.xml").getPath());
    t.setVolTmpl(HarmoniaTestHost.class.getResource("/volume.xml").getPath());
    t.setMetaDataTmpl(HarmoniaTestHost.class.getResource("/meta-data.yml").getPath());
    t.setUserDataTmpl(HarmoniaTestHost.class.getResource("/user-data.yml").getPath());
    t.setNetworkConfigTmpl(HarmoniaTestHost.class.getResource("/network-config.yml").getPath());

    Server s = new Server();
    s.setId(id);
    s.setCpu(2);
    s.setRam(1024);
    s.setDisk(10);
    s.setVolLookup(BASE);
    s.setExtraDisks(List.of(extras));
    s.setIp("192.0.2.10/24");
    s.setGateway("192.0.2.1");
    s.setMetaUrl("http://192.0.2.1:8080/cloud-init/");
    s.setTemplates(t);
    return s;
  }

  static ExtraDisk extra(String name) {
    ExtraDisk disk = new ExtraDisk();
    disk.setName(name);
    disk.setSize(10);
    disk.setPool("default");
    return disk;
  }

  static String path(String name) {
    return IMAGES + name + ".qcow2";
  }

  static String managedXml(String name, String... extras) {
    StringBuilder owned = new StringBuilder();
    StringBuilder devices = new StringBuilder();
    List<String> names = new ArrayList<>();
    names.add(name);
    for (String extra : extras) names.add(name + "-" + extra);
    char target = 'a';
    for (String disk : names) {
      owned.append("<mnem:disk path='%s'/>".formatted(path(disk)));
      devices.append(
          """
          <disk type='file' device='disk'>
            <source file='%s'/><target dev='vd%c'/>
          </disk>
          """
              .formatted(path(disk), target++));
    }
    return """
        <domain>
          <name>%s</name><memory unit='KiB'>1048576</memory><vcpu>2</vcpu>
          <metadata>
            <mnem:mnemosyne xmlns:mnem='%s'>
              <mnem:managedBy>mnemosyne</mnem:managedBy>
              <mnem:serverId>%s</mnem:serverId>
              <mnem:specVersion>1</mnem:specVersion>
              <mnem:disks>%s</mnem:disks>
              <mnem:init state='finished'/>
            </mnem:mnemosyne>
          </metadata>
          <devices>%s</devices>
        </domain>
        """
        .formatted(name, XmlUtil.MNEM_NS, name, owned, devices);
  }

  Domain existing(String name, String xml, boolean running) throws LibvirtException {
    Domain domain = mock(Domain.class, name);
    domains.add(domain);
    when(connect.domainLookupByName(name)).thenReturn(domain);
    when(domain.getXMLDesc(Domain.XMLFlags.INACTIVE)).thenReturn(xml);
    when(domain.getXMLDesc(0)).thenReturn(xml);
    when(domain.isActive()).thenReturn(running ? 1 : 0);
    return domain;
  }

  Domain unmanaged(String name) throws LibvirtException {
    return existing(
        name,
        "<domain><name>" + name + "</name><memory>1048576</memory><vcpu>2</vcpu></domain>",
        false);
  }

  static StorageVolInfo volumeInfo(long sizeGiB) {
    StorageVolInfo info = mock(StorageVolInfo.class);
    info.capacity = sizeGiB * GIB;
    return info;
  }

  StorageVol volume(String name) throws LibvirtException {
    StorageVol vol = mock(StorageVol.class, name + ".qcow2");
    StorageVolInfo info = volumeInfo(10);
    when(vol.getInfo()).thenReturn(info);
    when(vol.getPath()).thenReturn(path(name));
    when(connect.storageVolLookupByPath(path(name))).thenReturn(vol);
    return vol;
  }

  StorageVol reused(String name) throws LibvirtException {
    StorageVol vol = volume(name);
    when(pool.storageVolLookupByName(name + ".qcow2")).thenReturn(vol);
    return vol;
  }

  StorageVol blank(String name) throws LibvirtException {
    StorageVol vol = volume(name);
    LibvirtException missing = missing(Error.ErrorNumber.VIR_ERR_NO_STORAGE_VOL);
    when(pool.storageVolLookupByName(name + ".qcow2")).thenThrow(missing);
    when(pool.storageVolCreateXML(contains("<name>" + name + ".qcow2</name>"), eq(0)))
        .thenReturn(vol);
    return vol;
  }

  Domain newGuest(String name) throws LibvirtException {
    reused(name);
    Domain d = mock(Domain.class, name);
    when(connect.domainDefineXML(contains("<name>" + name + "</name>"))).thenReturn(d);
    when(connect.domainLookupByName(name)).thenReturn(d);
    when(d.isActive()).thenReturn(1);
    return d;
  }

  static LibvirtException failure(String message) {
    LibvirtException e = mock(LibvirtException.class);
    when(e.getMessage()).thenReturn(message);
    return e;
  }

  static LibvirtException missing(Error.ErrorNumber code) {
    LibvirtException e = failure("not found");
    Error error = mock(Error.class);
    when(error.getCode()).thenReturn(code);
    when(e.getError()).thenReturn(error);
    return e;
  }
}
