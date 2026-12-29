package com.mnemosyne.app.libvirt;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.http.CloudInitServer;
import com.mnemosyne.app.model.InitMarker;
import com.mnemosyne.app.model.Server;
import com.mnemosyne.app.utils.XmlUtil;
import com.sun.net.httpserver.HttpExchange;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.libvirt.Domain;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class HarmoniaPhoneHomeTest extends HarmoniaTestHost {
  private static HttpExchange confirmation(Server server) {
    HttpExchange exchange = mock(HttpExchange.class);
    String path =
        "/cloud-init/" + server.getName() + "/" + server.getInit().token() + "/phone-home";
    when(exchange.getRequestURI()).thenReturn(URI.create(path));
    when(exchange.getRequestMethod()).thenReturn("POST");
    when(exchange.getRequestBody()).thenReturn(new ByteArrayInputStream(new byte[0]));
    when(exchange.getResponseBody()).thenReturn(new ByteArrayOutputStream());
    return exchange;
  }

  private static void confirm(HttpExchange exchange) throws Exception {
    new CloudInitServer.CloudInitHandler().handle(exchange);
    verify(exchange).sendResponseHeaders(200, 0);
  }

  @Test
  void simultaneousConfirmationsWriteTheSameFinishedMarkerAndDiskOwnership() throws Exception {
    Domain d = newGuest("web-01");
    blank("web-01-data");
    Server web = server("web-01", extra("data"));
    plan(web);
    harmonia.reconcile(1);
    InitMarker pending = web.getInit();
    assertThat(pending.isPending()).isTrue();
    int requests = 4;
    var previousMarkers = new ConcurrentLinkedQueue<InitMarker>();
    doAnswer(
            call -> {
              previousMarkers.add(web.getInit());
              return null;
            })
        .when(d)
        .setMetadata(anyInt(), anyString(), anyString(), anyString(), anyInt());
    confirmConcurrently(web, requests);

    InitMarker finished = web.getInit();
    assertThat(previousMarkers).containsExactly(pending, finished, finished, finished);
    assertThat(finished.isFinished()).isTrue();
    assertThat(finished.finished()).isNotBlank();
    assertThat(finished.created()).isEqualTo(pending.created());
    assertThat(finished.token()).isEqualTo(pending.token());
    assertThat(CloudInitServer.initialized(pending.token())).isTrue();
    assertThat(CloudInitServer.unfinished()).isEmpty();
    ArgumentCaptor<String> writes = ArgumentCaptor.forClass(String.class);
    verify(d, times(requests))
        .setMetadata(
            eq(Domain.MetadataType.ELEMENT),
            writes.capture(),
            eq("mnem"),
            eq(XmlUtil.MNEM_NS),
            eq(Domain.ModificationImpact.CONFIG | Domain.ModificationImpact.LIVE));
    assertThat(writes.getAllValues()).containsOnly(writes.getValue());
    assertThat(writes.getValue())
        .contains(
            "<serverId>web-01</serverId>",
            "<disks><disk path='/images/web-01-data.qcow2'/></disks>",
            "<reused-disks><volume path='/images/web-01.qcow2'/></reused-disks>",
            finished.toXml());
  }

  private static void confirmConcurrently(Server web, int requests) throws Exception {
    CyclicBarrier ready = new CyclicBarrier(requests);
    ExecutorService guests = Executors.newFixedThreadPool(requests);
    try {
      List<Future<?>> responses = new ArrayList<>();
      for (int i = 0; i < requests; i++) {
        HttpExchange exchange = confirmation(web);
        responses.add(
            guests.submit(
                () -> {
                  ready.await(10, SECONDS);
                  confirm(exchange);
                  return null;
                }));
      }
      for (Future<?> response : responses) response.get(10, SECONDS);
    } finally {
      guests.shutdownNow();
      assertThat(guests.awaitTermination(10, SECONDS)).isTrue();
    }
  }

  @Test
  void firstGuestCanConfirmWhileTheOtherWorkersAreDefiningDomains() throws Exception {
    Server first = server("web-01");
    Server second = server("web-02");
    Server third = server("web-03");
    Domain web = newGuest(first.getName());
    Domain other = newGuest(second.getName());
    Domain last = newGuest(third.getName());
    CountDownLatch booted = new CountDownLatch(1);
    CountDownLatch defining = new CountDownLatch(2);
    CountDownLatch confirmed = new CountDownLatch(1);
    doAnswer(
            call -> {
              booted.countDown();
              return null;
            })
        .when(web)
        .create();
    var neighbors = Map.of(second.getName(), other, third.getName(), last);
    holdDefinitionsUntilConfirmed(neighbors, defining, confirmed);
    plan(first, second, third);

    ExecutorService caller = Executors.newSingleThreadExecutor();
    try {
      Future<?> applying = caller.submit(() -> harmonia.reconcile(3));
      assertThat(booted.await(10, SECONDS)).isTrue();
      assertThat(defining.await(10, SECONDS)).isTrue();
      assertThat(CloudInitServer.unfinished()).containsExactly("web-01", "web-02", "web-03");
      confirm(confirmation(first));
      confirmed.countDown();
      applying.get(10, SECONDS);
    } finally {
      confirmed.countDown();
      caller.shutdownNow();
      assertThat(caller.awaitTermination(10, SECONDS)).isTrue();
    }

    verifyConfirmationBeforeBoot(first, web, neighbors);
    assertThat(first.getInit().isFinished()).isTrue();
    assertThat(second.getInit().isPending()).isTrue();
    assertThat(third.getInit().isPending()).isTrue();
    assertThat(CloudInitServer.unfinished()).containsExactly("web-02", "web-03");
    assertThat(harmonia.hasPendingStop()).isFalse();
    assertThat(harmonia.failures()).isZero();
    assertThat(report()).contains("create: 3");
  }

  private void holdDefinitionsUntilConfirmed(
      Map<String, Domain> neighbors, CountDownLatch defining, CountDownLatch confirmed)
      throws Exception {
    for (var entry : neighbors.entrySet()) {
      when(connect.domainDefineXML(contains("<name>" + entry.getKey() + "</name>")))
          .thenAnswer(
              call -> {
                defining.countDown();
                assertThat(confirmed.await(10, SECONDS)).isTrue();
                return entry.getValue();
              });
    }
  }

  private static void verifyConfirmationBeforeBoot(
      Server first, Domain web, Map<String, Domain> neighbors) throws Exception {
    for (Domain d : neighbors.values()) {
      InOrder order = inOrder(web, d);
      order.verify(web).create();
      order
          .verify(web)
          .setMetadata(
              anyInt(), contains(first.getInit().toXml()), anyString(), anyString(), anyInt());
      order.verify(d).create();
      verify(d, never()).setMetadata(anyInt(), anyString(), anyString(), anyString(), anyInt());
    }
  }

  @Test
  void settleUsesPlanOrderAfterParallelBootAndDistinguishesTimeoutFailureAndConfirmation()
      throws Exception {
    Server first = server("web-01");
    Server second = server("web-02");
    Server third = server("web-03");
    for (Server s : List.of(first, second, third)) s.setLaunch(false);
    Domain ready = newGuest(first.getName());
    Domain failed = newGuest(second.getName());
    Domain pending = newGuest(third.getName());
    Domain running = newGuest("web-04");
    delayFirstBootUntilThird(ready, pending);
    plan(third, second, server("web-04"), first);
    assertThat(harmonia.hasPendingStop()).isFalse();
    harmonia.reconcile(2);
    assertThat(harmonia.hasPendingStop()).isTrue();
    confirm(confirmation(first));
    when(ready.isActive()).thenReturn(1, 0);
    when(pending.isActive()).thenReturn(1, 0);
    doThrow(failure("shutdown refused")).when(failed).shutdown();

    harmonia.settle(1);

    InOrder order = inOrder(ready, failed, pending);
    order.verify(ready).shutdown();
    order.verify(failed).shutdown();
    order.verify(pending).shutdown();
    verify(running, never()).shutdown();
    verify(failed, never()).destroy();
    assertThat(report())
        .containsSubsequence(
            "+ web-01  (off after init)",
            "stop: 2, skipped: 1",
            "- web-01  (initialized)",
            "· web-02  (shutdown failed: shutdown refused)",
            "- web-03  (cloud-init did not finish)")
        .doesNotContain("- web-04");
    assertThat(harmonia.failures()).isOne();
  }

  private static void delayFirstBootUntilThird(Domain ready, Domain pending) throws Exception {
    CountDownLatch thirdBoot = new CountDownLatch(1);
    doAnswer(
            call -> {
              assertThat(thirdBoot.await(10, SECONDS)).isTrue();
              return null;
            })
        .when(ready)
        .create();
    doAnswer(
            call -> {
              thirdBoot.countDown();
              return null;
            })
        .when(pending)
        .create();
  }
}
