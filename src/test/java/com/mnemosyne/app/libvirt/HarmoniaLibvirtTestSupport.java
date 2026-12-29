package com.mnemosyne.app.libvirt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.mnemosyne.app.http.CloudInitServer;
import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.ExtraDisk;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.model.Templates;
import com.mnemosyne.app.utils.XmlUtil;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;
import org.libvirt.StorageVol;
import org.mockito.ArgumentCaptor;

/**
 * The reconciler against real libvirt: libvirt-java, JNA and libvirt's own XML handling, with the
 * in-memory test driver standing in for the hypervisor. The unit tests mock {@link Connect}, so
 * they cannot tell whether libvirt accepts what Mnemosyne sends it or hands back what Mnemosyne
 * expects to read; this is where that is checked.
 *
 * <p>Each test opens its own {@code test:///} connection to {@code libvirt/test-node.xml}, which
 * gives it a private host in that file's state. A "run" is a new {@link Harmonia} on the same
 * connection, so a second run sees what the first one left behind, as it would on a real host.
 *
 * <p>What the driver cannot do decides what is not covered here: it has no volume resize, no block
 * resize and no attach to the persistent config, so growing a disk and adding one to an existing VM
 * stay with the unit tests. For the same reason a root disk is never cloned here but found in the
 * pool, except in the one test that is about the clone being taken back.
 *
 * <p>Needs the libvirt client library ({@code libvirt0}); no daemon, no KVM and no network. Run
 * with {@code mvn verify}.
 */
abstract class HarmoniaLibvirtTestSupport {

  protected static final String IMAGES = "/var/lib/libvirt/images/";
  protected static final String BASE_IMAGE = "debian-13-genericcloud-amd64.qcow2";

  protected Connect connect;
  protected final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private PrintStream stdout;

  /**
   * Skips the class on a machine without the libvirt client library, instead of failing every test
   * with the same link error. In CI (GitHub sets {@code CI=true}) a missing library is a broken job
   * and still fails.
   */
  @BeforeAll
  static void libvirtPresent() {
    try {
      new Connect("test:///default").close();
    } catch (UnsatisfiedLinkError | NoClassDefFoundError | LibvirtException e) {
      if ("true".equals(System.getenv("CI"))) throw new IllegalStateException(e);
      Assumptions.abort(
          "libvirt client library not found - install libvirt0 (apt) or libvirt (brew),"
              + " and on macOS run with -Djna.library.path=/opt/homebrew/lib");
    }
  }

  @BeforeEach
  void openHost() throws Exception {
    Path node =
        Path.of(HarmoniaLibvirtTestSupport.class.getResource("/libvirt/test-node.xml").toURI());
    connect = new Connect("test://" + node.toAbsolutePath());
    stdout = System.out;
    System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
  }

  @AfterEach
  void closeHost() throws LibvirtException {
    System.setOut(stdout);
    CloudInitServer.clear();
    if (connect != null) connect.close();
  }

  // Inventory

  /** The shipped domain and volume templates, so libvirt is shown exactly what users run. */
  protected static Templates templates() {
    Templates t = new Templates();
    t.setServerTmpl("templates/server.xml");
    t.setVolTmpl("templates/volume.xml");
    t.setMetaDataTmpl(HarmoniaLibvirtTestSupport.class.getResource("/meta-data.yml").getPath());
    t.setUserDataTmpl(HarmoniaLibvirtTestSupport.class.getResource("/user-data.yml").getPath());
    t.setNetworkConfigTmpl(
        HarmoniaLibvirtTestSupport.class.getResource("/network-config.yml").getPath());
    return t;
  }

  protected static Server server(String id) {
    Server s = new Server();
    s.setId(id);
    s.setCpu(2);
    s.setRam(1024);
    s.setDisk(20);
    s.setPool("default");
    s.setNetwork("default");
    s.setIp("192.168.122.40/24");
    s.setGateway("192.168.122.1");
    s.setVolLookup(BASE_IMAGE);
    s.setMetaUrl("http://192.168.122.1:8080/cloud-init/");
    s.setTemplates(templates());
    return s;
  }

  protected static ExtraDisk extraDisk(String name, int sizeGiB) {
    ExtraDisk d = new ExtraDisk();
    d.setName(name);
    d.setSize(sizeGiB);
    d.setPool("default");
    return d;
  }

  protected static Map<String, Server> inventory(Server... servers) {
    Map<String, Server> m = new LinkedHashMap<>();
    for (Server s : servers) m.put(s.getId(), s);
    return m;
  }

  // Runs

  /** One run: plan, preflight, apply. Returns the Harmonia so the caller can read what it did. */
  protected Harmonia apply(Map<String, Server> servers, int parallel) throws LibvirtException {
    Harmonia h = new Harmonia("it", connect);
    h.plan(servers, false);
    assertThat(h.preflight().getProblems()).isEmpty();
    h.reconcile(parallel);
    h.settle(parallel);
    return h;
  }

  /** Creates the servers and has every one of them phone home, as a finished first run would. */
  protected void createAndInitialize(Server... servers) throws Exception {
    Harmonia h = apply(inventory(servers), 1);
    assertThat(h.failures()).isZero();
    for (Server s : servers) assertThat(phoneHome(s.getName(), state(s.getName()))).isEqualTo(200);
  }

  /** What cloud-init's phone_home does at the end of the guest's first boot. */
  protected static int phoneHome(String name, DomainState state) throws Exception {
    HttpExchange exchange = mock(HttpExchange.class);
    when(exchange.getRequestURI())
        .thenReturn(URI.create("/cloud-init/" + name + "/" + state.init().token() + "/phone-home"));
    when(exchange.getRequestMethod()).thenReturn("POST");
    when(exchange.getRequestBody())
        .thenReturn(new ByteArrayInputStream("instance_id=x".getBytes(StandardCharsets.UTF_8)));
    when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
    when(exchange.getResponseHeaders()).thenReturn(new Headers());
    new CloudInitServer.CloudInitHandler().handle(exchange);
    ArgumentCaptor<Integer> status = ArgumentCaptor.forClass(Integer.class);
    verify(exchange).sendResponseHeaders(status.capture(), anyLong());
    return status.getValue();
  }

  // The host, as libvirt reports it

  protected DomainState state(String name) throws LibvirtException {
    Domain d = connect.domainLookupByName(name);
    try {
      return XmlUtil.getShortState(d.getXMLDesc(Domain.XMLFlags.INACTIVE))
          .withRuntime(d.isActive() == 1, d.getAutostart());
    } finally {
      d.free();
    }
  }

  protected long capacityBytes(String path) throws LibvirtException {
    StorageVol volume = connect.storageVolLookupByPath(path);
    try {
      return volume.getInfo().capacity;
    } finally {
      volume.free();
    }
  }

  protected boolean volumeExists(String path) {
    try {
      StorageVol v = connect.storageVolLookupByPath(path);
      v.free();
      return true;
    } catch (LibvirtException e) {
      return false;
    }
  }
}
