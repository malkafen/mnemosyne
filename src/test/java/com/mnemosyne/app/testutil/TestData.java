package com.mnemosyne.app.testutil;

import com.mnemosyne.app.model.DomainState;
import com.mnemosyne.app.model.DomainStateBuilder;
import com.mnemosyne.app.model.Server;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class TestData {

  private TestData() {}
  ;

  private static final String[] testServers = {"toCreate", "toUpdate", "toAdopt"};
  private static final int testCpu = 6;
  private static final int testRam = 4096;
  private static final String testIp = "192.168.70.70/24";
  private static final String testGateway = "192.168.70.1";
  public static final List<String> DISKPATHS =
      List.of("/var/lib/libvirt/images/toDelete-vm", "/var/lib/libvirt/images/test-data");

  /** The same disks as {@link #DISKPATHS}, as a domain reports them. */
  public static final List<DomainState.Disk> DISKS =
      List.of(
          new DomainState.Disk("vda", DISKPATHS.get(0), null).markOwned(),
          new DomainState.Disk("vdb", DISKPATHS.get(1), null).markOwned());

  private static Server ServerFactory(String name) {
    Server s = new Server();
    s.setId(name);
    s.setCpu(testCpu);
    s.setRam(testRam);
    s.setIp(testIp);
    s.setGateway(testGateway);
    return s;
  }

  public static Map<String, Server> sampleServers() {

    Map<String, Server> servers = new HashMap<>();

    for (String name : testServers) {
      Server s = ServerFactory(name);
      servers.put(s.getId(), s);
    }
    return servers;
  }

  public static DomainStateBuilder runningDomain(
      String name, int cpu, long ram, DomainState.Disk... disks) {
    return DomainState.builder(name, cpu, ram).disks(List.of(disks)).runtime(true, false);
  }

  // Every sample server keeps the default launch:true and an unset autostart, so the domains are
  // running and their autostart is left out of the diff.
  public static List<DomainState> sampleDomainStates() {
    return new ArrayList<>(
        List.of(
            runningDomain("toUpdate", testCpu + 1, testRam)
                .metadata("toUpdate", "1", "mnemosyne")
                .build(),
            runningDomain("toDelete-vm", testCpu, testRam)
                .metadata("toDelete-id", "1", "mnemosyne")
                .disks(DISKS)
                .build(),
            runningDomain("neverToDelete", testCpu, testRam).build(),
            runningDomain("toAdopt", testCpu, testRam).build()));
  }
}
