package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.libvirt.Connect;
import org.libvirt.LibvirtException;
import org.mockito.MockedStatic;

abstract class WarmPoolITSupport {
  @TempDir Path dir;
  SandboxService service;
  MockedStatic<Hypervisor> hypervisor;
  WarmPool pool;
  Lease pending;
  List<String> probe = List.of("true");

  Path pin(Lease lease) {
    return dir.resolve(lease.id() + ".known_hosts");
  }

  @BeforeEach
  void start() throws Exception {
    Connect connection = connect();
    configureHypervisor(connection);
    configureService();
    configureServiceStubs(connection);
  }

  private Connect connect() throws Exception {
    try {
      return new Connect("test:///default");
    } catch (UnsatisfiedLinkError | NoClassDefFoundError | LibvirtException e) {
      if ("true".equals(System.getenv("CI"))) throw new IllegalStateException(e);
      Assumptions.abort("libvirt test driver unavailable");
      throw new AssertionError("Aborted test setup");
    }
  }

  private void configureHypervisor(Connect connection) {
    hypervisor = mockStatic(Hypervisor.class);
    hypervisor
        .when(() -> Hypervisor.connect(anyString(), anyString(), anyString(), anyInt(), eq(false)))
        .thenReturn(connection);
  }

  private void configureService() throws Exception {
    var config =
        Files.readString(Path.of(SandboxCliTest.FILE))
            .replace("lab-net", "default")
            .replace("lab-images", "default-pool");
    var p = SandboxProfile.load(Files.writeString(dir.resolve("pool.yml"), config));
    service = spy(new SandboxService(p, dir, Duration.ofSeconds(10)));
    pool = new WarmPool(p, "debian-13", p.defaults());
    pending = pendingGuest(p);
  }

  private Lease pendingGuest(SandboxProfile profile) {
    var now = Instant.now();
    return new Lease(
        "sb-" + "cd".repeat(16),
        profile.owner(),
        "warming-trial",
        profile.pool(),
        profile.network(),
        pool.os(),
        profile.addresses().get(0),
        1,
        1024,
        10,
        now.getEpochSecond(),
        now.plus(profile.defaults().ttl()).getEpochSecond(),
        null);
  }

  private void configureServiceStubs(Connect connection) throws Exception {
    stubWarm(connection);
    stubReady();
    stubGuestProbe();
  }

  private void stubWarm(Connect connection) throws Exception {
    doAnswer(
            i -> {
              SandboxExtendIT.defineGuest(connection, pending);
              return List.of(pending);
            })
        .when(service)
        .warm(any(), eq(false));
  }

  private void stubReady() throws Exception {
    doAnswer(
            i -> {
              Files.writeString(pin(i.getArgument(0)), "pin");
              return null;
            })
        .when(service)
        .ready(any());
  }

  private void stubGuestProbe() throws Exception {
    doAnswer(
            i -> {
              var guest = spy((Guest) i.callRealMethod());
              doAnswer(
                      call -> {
                        var args = (List<?>) call.callRealMethod();
                        assertTrue(args.contains("-oStrictHostKeyChecking=yes"));
                        assertTrue(args.contains("-oUserKnownHostsFile=" + pin(i.getArgument(0))));
                        assertTrue(
                            args.get(args.size() - 1)
                                .toString()
                                .contains("cloud-init status --wait"));
                        return probe;
                      })
                  .when(guest)
                  .pinnedReadinessProbe();
              return guest;
            })
        .when(service)
        .guest(any());
  }

  @AfterEach
  void close() throws Exception {
    if (hypervisor != null) hypervisor.close();
    if (service != null) service.close();
  }

  Lease secondGuest(long created, long expires) {
    return new Lease(
        "sb-" + "de".repeat(16),
        pending.owner(),
        pending.session(),
        pending.pool(),
        pending.network(),
        pending.os(),
        pool.profile().addresses().get(1),
        1,
        1024,
        10,
        created,
        expires,
        null);
  }

  List<JsonNode> runCli(int status, String command) throws Exception {
    var stdout = System.out;
    var stderr = System.err;
    var output = new ByteArrayOutputStream();
    var errors = new ByteArrayOutputStream();
    doNothing().when(service).close();
    try (var clients =
            mockConstruction(
                SandboxCli.class,
                withSettings().defaultAnswer(CALLS_REAL_METHODS),
                (cli, ctx) -> doReturn(service).when(cli).service(any()));
        var out = new PrintStream(output, true, StandardCharsets.UTF_8);
        var err = new PrintStream(errors, true, StandardCharsets.UTF_8)) {
      System.setOut(out);
      System.setErr(err);
      var args = new ArrayList<>(List.of("--profile", dir.resolve("pool.yml").toString()));
      args.addAll(List.of(command.split(" ")));
      args.addAll(List.of("--os", pool.os()));
      assertEquals(
          status,
          SandboxCli.execute(args.toArray(String[]::new)),
          errors.toString(StandardCharsets.UTF_8));
      verify(clients.constructed().get(0)).service(pool.profile());
    } finally {
      System.setOut(stdout);
      System.setErr(stderr);
      doCallRealMethod().when(service).close();
    }
    assertEquals(0, (status == 0 ? errors : output).size());
    var lines = (status == 0 ? output : errors).toString(StandardCharsets.UTF_8).lines().toList();
    if (status == 0) assertEquals(1, lines.size());
    var parsed = new ArrayList<JsonNode>();
    var json = new ObjectMapper();
    for (var line : lines) parsed.add(json.readTree(line));
    return parsed;
  }
}
