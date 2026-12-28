package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class LabSetupTest {
  @TempDir Path dir;

  private static final String LAB =
      """
      sandboxes:
        app:
          os: debian-13
          dependsOn: [db]
          setup: ["prepare app"]
        db:
          os: debian-13
          setup:
            - "init 'db'"
            - "start db"
          healthcheck: "test db"
      """;
  private final SandboxLab lab = new SandboxLab();
  private final SandboxService service = mock(SandboxService.class);
  private final Guest db = mock(Guest.class);
  private final Guest app = mock(Guest.class);
  private final Lease dbLease = lease("db", "a");
  private final Lease appLease = lease("app", "b");

  private static Lease lease(String name, String prefix) {
    return new Lease(
        "sb-" + prefix.repeat(32),
        "ci",
        "lab-job",
        "images",
        "lab-net",
        "debian-13",
        "192.0.2.10/24",
        1,
        1024,
        10,
        10,
        70,
        name);
  }

  @BeforeEach
  void prepare() throws Exception {
    lab.file = Files.writeString(dir.resolve("lab.yml"), LAB);
    lab.cli = mock(SandboxCli.class);
    lab.cli.file = Path.of(SandboxCliTest.FILE);
    when(lab.cli.service(any())).thenReturn(service);
    when(service.lock(any()))
        .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
    when(service.lab(any(), anyBoolean())).thenReturn(List.of(appLease, dbLease));
    when(service.remaining(any())).thenReturn(Duration.ofSeconds(5));
    when(service.sessionGuest(dbLease)).thenReturn(db);
    when(service.sessionGuest(appLease)).thenReturn(app);
    when(db.pinnedCommand(any())).thenReturn(List.of("true"));
    when(app.pinnedCommand(any())).thenReturn(List.of("true"));
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "dependsOn: [absent]", "dependsOn: [DB]", "dependsOn: [db, db]", "dependsOn: [app]",
        "dependsOn: []\n    healthcheck: ' '", "setup: [false]", "setup: [null]", "setup: ['']",
        "setup: ['   ']", "setup: echo", "healthcheck: false", "healthcheck: ['test']",
        "healthcheck: \"x\\0y\""
      })
  void invalidSetupNeverConnects(String field) throws Exception {
    Files.writeString(
        lab.file,
        "sandboxes:\n  app:\n    os: debian-13\n    " + field + "\n  db: {os: debian-13}\n");
    assertThrows(IllegalArgumentException.class, lab::call);
    verify(lab.cli, never()).service(any());
  }

  @Test
  void rejectsDependencyCycleBeforeConnecting() throws Exception {
    Files.writeString(
        lab.file, LAB.replace("    healthcheck:", "    dependsOn: [app]\n    healthcheck:"));
    var error = assertThrows(IllegalArgumentException.class, lab::call);
    assertTrue(error.getMessage().contains("cycles"));
    verify(lab.cli, never()).service(any());
  }

  private JsonNode runLab() throws Exception {
    var stdout = System.out;
    var bytes = new ByteArrayOutputStream();
    try (var out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      System.setOut(out);
      assertEquals(0, lab.call());
    } finally {
      System.setOut(stdout);
    }
    assertFalse(bytes.toString(StandardCharsets.UTF_8).contains("prepare app"));
    assertFalse(bytes.toString(StandardCharsets.UTF_8).contains("test db"));
    return new ObjectMapper().readTree(bytes.toByteArray());
  }

  @Test
  void ordersEachRoleOnceAfterAllItsDependencies() {
    var roles = new LinkedHashMap<String, LabSetup>();
    roles.put("app", new LabSetup("app", List.of("db", "cache"), List.of(), null));
    roles.put("db", new LabSetup("db", List.of("data"), List.of(), null));
    roles.put("cache", new LabSetup("cache", List.of("data"), List.of(), null));
    roles.put("data", new LabSetup("data", List.of(), List.of(), null));
    assertEquals(
        List.of("data", "db", "cache", "app"),
        LabSetup.order(roles).stream().map(LabSetup::role).toList());
  }

  @Test
  void previewDoesNotProbeOrRunCommands() throws Exception {
    lab.dry = true;
    var plan = runLab();
    assertEquals("app", plan.at("/0/name").asText());
    assertEquals(2, plan.at("/0/setupOrder").asInt());
    assertEquals("db", plan.at("/0/dependsOn/0").asText());
    assertEquals(1, plan.at("/1/setupOrder").asInt());
    assertEquals(2, plan.at("/1/setupSteps").asInt());
    assertTrue(plan.at("/1/healthcheck").asBoolean());
    verify(service).lab(any(), eq(true));
    verify(service, never()).ready(any());
    verify(service, never()).sessionGuest(any());
    verifyNoInteractions(app, db);
  }

  @Test
  void waitsForHealthyDependencyThenReturnsFileOrder() throws Exception {
    var check = List.of("sh", "-c", "test db");
    when(db.pinnedCommand(check)).thenReturn(List.of("false")).thenReturn(List.of("true"));
    var guests = runLab();
    var order = inOrder(service, db, app);
    order.verify(service).ready(dbLease);
    order.verify(db).pinnedCommand(List.of("sh", "-c", "init 'db'"));
    order.verify(db).pinnedCommand(List.of("sh", "-c", "start db"));
    order.verify(db, times(2)).pinnedCommand(check);
    order.verify(service).ready(appLease);
    order.verify(app).pinnedCommand(List.of("sh", "-c", "prepare app"));
    assertEquals("app", guests.get(0).path("name").asText());
    assertEquals("db", guests.get(1).path("name").asText());
  }

  @Test
  void setupFailureStopsTheLabAndRetainsBothGuests() throws Exception {
    when(db.pinnedCommand(any())).thenReturn(List.of("false"));
    var failure = assertThrows(IOException.class, lab::call);
    assertEquals("db setup step 1 failed (exit 1)", failure.getMessage());
    verify(db).pinnedCommand(any());
    verify(service, never()).ready(appLease);
    verify(service, never()).remove(any());
    verifyNoInteractions(app);
  }

  @Test
  void healthcheckRetriesShareOneDeadline() throws Exception {
    Files.writeString(lab.file, "sandboxes: {db: {os: debian-13, healthcheck: 'test db'}}");
    when(service.lab(any(), anyBoolean())).thenReturn(List.of(dbLease));
    when(service.remaining(dbLease)).thenReturn(Duration.ofMillis(100));
    when(db.pinnedCommand(any())).thenReturn(List.of("false"));
    var failure = assertThrows(TimeoutException.class, lab::call);
    assertEquals("db healthcheck timed out", failure.getMessage());
    verify(db).pinnedCommand(any());
  }

  @ParameterizedTest
  @ValueSource(ints = {125, 255})
  void transportAndIdentityFailuresAreFatal(int status) throws Exception {
    var check = List.of("sh", "-c", "test db");
    when(db.pinnedCommand(check)).thenReturn(List.of("sh", "-c", "exit " + status));
    var failure = assertThrows(IOException.class, lab::call);
    assertEquals("db healthcheck failed (exit " + status + ")", failure.getMessage());
    verify(db).pinnedCommand(check);
    verify(service, never()).ready(appLease);
    verifyNoInteractions(app);
  }

  @Test
  void changedDependencyBlocksSetupOnItsConsumer() throws Exception {
    when(service.sessionGuest(dbLease))
        .thenReturn(db, db, db)
        .thenThrow(new IllegalStateException("lease changed"));
    var failure = assertThrows(IllegalStateException.class, lab::call);
    assertEquals("lease changed", failure.getMessage());
    verifyNoInteractions(app);
  }
}
