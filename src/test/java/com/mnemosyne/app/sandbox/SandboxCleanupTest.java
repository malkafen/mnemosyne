package com.mnemosyne.app.sandbox;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;

class SandboxCleanupTest {
  private static final Lease FIRST = SandboxCliTest.L;
  private static final Lease SECOND = guest("c", "job");
  private static final Lease OTHER = guest("d", "another");
  private MockedConstruction<SandboxService> services;
  private SandboxService service;

  private static Lease guest(String digit, String session) {
    return new Lease(
        "sb-" + digit.repeat(32),
        FIRST.owner(),
        session,
        FIRST.pool(),
        FIRST.network(),
        FIRST.os(),
        FIRST.cidr(),
        1,
        1024,
        10,
        10,
        70,
        null);
  }

  @BeforeEach
  void prepare() {
    services =
        mockConstruction(
            SandboxService.class,
            (s, c) -> {
              service = s;
              when(s.lock(any()))
                  .thenAnswer(i -> ((SandboxService.Work<?>) i.getArgument(0)).perform());
              when(s.list())
                  .thenReturn(
                      List.of(
                          new SandboxStore.Entry(FIRST, true),
                          new SandboxStore.Entry(OTHER, true),
                          new SandboxStore.Entry(SECOND, false)));
              doThrow(new IllegalStateException("network changed")).when(s).previewRemoval(OTHER);
              doThrow(new IllegalStateException("disk in use")).when(s).remove(FIRST);
            });
  }

  @AfterEach
  void close() {
    services.close();
  }

  private JsonNode destroy(int status, String args) throws Exception {
    var saved = System.out;
    var bytes = new ByteArrayOutputStream();
    try (var out = new PrintStream(bytes, true, StandardCharsets.UTF_8)) {
      System.setOut(out);
      assertEquals(
          status,
          SandboxCli.execute(("-f " + SandboxCliTest.FILE + " destroy " + args).split(" ")));
    } finally {
      System.setOut(saved);
    }
    assertEquals(1, services.constructed().size());
    verify(service).lock(any());
    verify(service).list();
    return new ObjectMapper().readTree(bytes.toByteArray());
  }

  @Test
  void explicitIdKeepsObjectResponse() throws Exception {
    var result = destroy(0, SECOND.id());
    assertTrue(result.isObject());
    assertEquals("destroyed", result.path("status").asText());
    verify(service).remove(SECOND);
  }

  @Test
  void previewChecksEveryGuestInInputOrder() throws Exception {
    var results = destroy(0, SECOND.id() + " " + FIRST.id() + " --dry-run");
    assertEquals(2, results.size());
    assertEquals(SECOND.id(), results.at("/0/id").asText());
    assertEquals(FIRST.id(), results.at("/1/id").asText());
    for (var result : results) assertEquals("would_destroy", result.path("status").asText());
    verify(service).previewRemoval(FIRST);
    verify(service).previewRemoval(SECOND);
    verify(service, never()).remove(any());
  }

  @Test
  void sessionContinuesAfterFailure() throws Exception {
    var results = destroy(1, "--session job");
    assertEquals(2, results.size());
    assertEquals("cleanup_failed", results.at("/0/status").asText());
    assertEquals("disk in use", results.at("/0/message").asText());
    assertEquals("destroyed", results.at("/1/status").asText());
    verify(service).remove(SECOND);
    verify(service, never()).remove(OTHER);
  }

  @Test
  void unknownOrForeignIdDoesNotBlockTheNextGuest() throws Exception {
    var results = destroy(1, "sb-" + "a".repeat(32) + " " + SECOND.id());
    assertEquals("cleanup_failed", results.at("/0/status").asText());
    assertFalse(results.get(0).has("owner"));
    assertEquals("destroyed", results.at("/1/status").asText());
    verify(service).remove(SECOND);
    verify(service).remove(any());
  }

  @ParameterizedTest
  @ValueSource(strings = {"job", "absent"})
  void sessionPreviewAlwaysReturnsAnArray(String session) throws Exception {
    var results = destroy(0, "--dry-run --session " + session);
    assertTrue(results.isArray());
    assertEquals(session.equals("job") ? 2 : 0, results.size());
    verify(service, never()).remove(any());
  }

  @Test
  void sessionWithOneGuestStillReturnsAnArrayOnPreviewFailure() throws Exception {
    var results = destroy(1, "--session another --dry-run");
    assertTrue(results.isArray());
    assertEquals(1, results.size());
    assertEquals("cleanup_failed", results.at("/0/status").asText());
    assertEquals("network changed", results.at("/0/message").asText());
    verify(service, never()).remove(any());
  }

  @Test
  void invalidSelectionNeverConnects() {
    for (String args :
        List.of(
            "--session=",
            FIRST.id() + " --session job",
            FIRST.id() + " " + FIRST.id(),
            FIRST.id() + " bad")) {
      assertEquals(
          2, SandboxCli.execute(("-f " + SandboxCliTest.FILE + " destroy " + args).split(" ")));
    }
    assertTrue(services.constructed().isEmpty());
  }
}
