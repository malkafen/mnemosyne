package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class SandboxCommandsTest {
  @ParameterizedTest
  @CsvSource({"false,0,true", "true,0,true", "true,23,false", "false,23,true"})
  void commandStatusAndRetention(boolean keep, int code, boolean remove) throws Exception {
    var l = SandboxCliTest.L;
    var guest = mock(Guest.class);
    List<String> args =
        new ArrayList<>(List.of("-f", SandboxCliTest.FILE, "run", "--os", "debian-13"));
    if (keep) args.add("--keep-on-failure");
    var argv = List.of("printf", "%s", "a b", "--", "@foo", "--dry-run");
    args.add("--");
    args.addAll(argv);
    var limit = Duration.ofSeconds(10);
    when(guest.exec(argv, limit)).thenReturn(code);
    try (var services =
        mockConstruction(
            SandboxService.class,
            (s, c) -> {
              when(s.lock(any()))
                  .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
              when(s.provision(
                      argThat(r -> l.os().equals(r.os()) && r.count() == 1 && r.name() == null),
                      eq(false)))
                  .thenReturn(List.of(l));
              when(s.guest(l)).thenReturn(guest);
              when(s.remaining(l)).thenReturn(limit);
            })) {
      assertEquals(code, SandboxCli.execute(args.toArray(String[]::new)));
      verify(guest).exec(argv, limit);
      verify(services.constructed().get(0), times(remove ? 1 : 0)).removeAfterRun(l);
    }
  }

  @Test
  void noProvisioningWithoutCommand() {
    try (var services = mockConstruction(SandboxService.class)) {
      assertEquals(2, SandboxCli.execute("run", "--os", "debian-13", "--"));
      assertTrue(services.constructed().isEmpty());
    }
  }
}
