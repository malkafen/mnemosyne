package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.libvirt.Hypervisor;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WarmPoolTest {
  @Test
  void warmPreviewUsesCapacityAndPreflightWithoutCreatingOrCheckingSsh(@TempDir Path dir)
      throws Exception {
    var profile = SandboxCliTest.profile(dir);
    var pool = new WarmPool(profile, "debian-13", profile.defaults());
    try (var hypervisor = mockStatic(Hypervisor.class);
        var provisioners = mockConstruction(Provisioner.class)) {
      SandboxCliTest.connect(hypervisor);
      try (var service = spy(new SandboxService(profile, dir, Duration.ofSeconds(20)))) {
        var leases = pool.fill(service, 2, true);
        assertEquals(2, leases.size());
        assertTrue(leases.stream().allMatch(l -> l.session().startsWith("warming-")));
        verify(service, never()).ready(any());
        for (var p : provisioners.constructed()) {
          verify(p).preflight(anyString(), anyString(), anyString(), eq(10));
          verify(p, never()).create(any(), anyString(), anyString(), any());
        }
      }
    }
  }

  @Test
  void ordinaryLeasesAreNeverCandidatesEvenWithPoolLikeNames() throws Exception {
    var p = SandboxProfile.load(Path.of(SandboxCliTest.FILE));
    var pool = new WarmPool(p, "debian-13", p.defaults());
    var service = mock(SandboxService.class);
    long now = Instant.now().getEpochSecond();
    var ordinary =
        new Lease(
            SandboxCliTest.L.id(),
            p.owner(),
            "job",
            p.pool(),
            p.network(),
            pool.os(),
            p.addresses().get(0),
            1,
            1024,
            10,
            now,
            now + 1800,
            "warm-agent");
    when(service.list()).thenReturn(List.of(new SandboxStore.Entry(ordinary, true)));
    assertThrows(IllegalStateException.class, () -> pool.acquire(service, Duration.ZERO));
    verify(service, never()).guest(any());
  }

  @Test
  void invalidShapesNeverConnect() {
    try (var services = mockConstruction(SandboxService.class)) {
      for (String args :
          List.of(
              "warm --os debian-13 --count 3",
              "warm --os wrong",
              "acquire --os debian-13 --ttl 4d")) {
        assertEquals(2, SandboxCli.execute(("-f " + SandboxCliTest.FILE + " " + args).split(" ")));
      }
      assertTrue(services.constructed().isEmpty());
    }
  }
}
