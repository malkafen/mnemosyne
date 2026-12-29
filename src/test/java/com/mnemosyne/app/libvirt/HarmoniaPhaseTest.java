package com.mnemosyne.app.libvirt;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.model.Server;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;

class HarmoniaPhaseTest extends HarmoniaTestHost {
  private Domain stopped(String name) throws LibvirtException {
    volume(name);
    return existing(name, managedXml(name), false);
  }

  private List<Domain> planStarts(int count) throws LibvirtException {
    List<Domain> domains = new ArrayList<>();
    List<Server> servers = new ArrayList<>();
    for (int i = 1; i <= count; i++) {
      String name = "web-0" + i;
      domains.add(stopped(name));
      servers.add(server(name));
    }
    plan(servers.toArray(Server[]::new));
    return domains;
  }

  @ParameterizedTest
  @CsvSource({"1,3", "0,3", "-2,3", "8,1"})
  void oneEffectiveWorkerRunsOnTheCaller(int parallel, int entries) throws Exception {
    var callers = new ConcurrentLinkedQueue<Thread>();
    for (Domain d : planStarts(entries)) {
      doAnswer(
              call -> {
                callers.add(Thread.currentThread());
                return null;
              })
          .when(d)
          .create();
    }

    harmonia.reconcile(parallel);

    assertThat(callers).hasSize(entries).containsOnly(Thread.currentThread());
    assertThat(harmonia.failures()).isZero();
  }

  @ParameterizedTest
  @CsvSource({"2,6", "8,3"})
  void phaseUsesOnlyTheBoundedSetOfNamedDaemonWorkers(int parallel, int entries) throws Exception {
    int limit = Math.min(parallel, entries);
    Set<Thread> workers = ConcurrentHashMap.newKeySet();
    CyclicBarrier wave = new CyclicBarrier(limit);
    for (Domain d : planStarts(entries)) {
      doAnswer(
              call -> {
                workers.add(Thread.currentThread());
                wave.await(10, SECONDS);
                return null;
              })
          .when(d)
          .create();
    }

    harmonia.reconcile(parallel);

    assertThat(workers)
        .hasSize(limit)
        .allSatisfy(
            t -> {
              assertThat(t.isDaemon()).isTrue();
              assertThat(t.getName()).matches("mnemosyne-apply-[1-9][0-9]*");
            });
    assertThat(report()).contains("update: " + entries);
    assertThat(harmonia.failures()).isZero();
  }

  @Test
  void reportFollowsThePlanWhenThreeUpdatesFinishInReverseOrder() throws Exception {
    List<Domain> domains = planStarts(5);
    CountDownLatch thirdDone = new CountDownLatch(1);
    CountDownLatch secondDone = new CountDownLatch(1);
    CountDownLatch firstStarted = new CountDownLatch(1);
    // A queued entry can only start after a worker has completed its entire previous entry,
    // including the report. Keep the fourth busy so only the second can release the fifth.
    doAnswer(
            call -> {
              assertThat(secondDone.await(10, SECONDS)).isTrue();
              firstStarted.countDown();
              return null;
            })
        .when(domains.get(0))
        .create();
    doAnswer(
            call -> {
              assertThat(thirdDone.await(10, SECONDS)).isTrue();
              return null;
            })
        .when(domains.get(1))
        .create();
    doAnswer(
            call -> {
              thirdDone.countDown();
              assertThat(firstStarted.await(10, SECONDS)).isTrue();
              return null;
            })
        .when(domains.get(3))
        .create();
    doAnswer(
            call -> {
              secondDone.countDown();
              return null;
            })
        .when(domains.get(4))
        .create();

    harmonia.reconcile(3);

    assertThat(report().lines().map(String::strip).filter(s -> !s.isEmpty()))
        .containsExactly(
            "[ test ]  update: 5",
            "~ web-01  (power off->on)",
            "~ web-02  (power off->on)",
            "~ web-03  (power off->on)",
            "~ web-04  (power off->on)",
            "~ web-05  (power off->on)");
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void unexpectedWorkerFailureIsRaisedAfterQueuedWorkAndItsReport(boolean error) throws Exception {
    List<Domain> domains = planStarts(4);
    Throwable unexpected;
    if (error) {
      unexpected = new AssertionError("worker failed");
      doThrow(unexpected).when(domains.get(0)).create();
    } else {
      unexpected = new IllegalStateException("cannot read error");
      LibvirtException broken = mock(LibvirtException.class);
      when(broken.getMessage()).thenThrow(unexpected);
      when(connect.domainLookupByName("web-01")).thenThrow(broken);
    }
    CountDownLatch queued = new CountDownLatch(1);
    doAnswer(
            call -> {
              assertThat(queued.await(10, SECONDS)).isTrue();
              return null;
            })
        .when(domains.get(1))
        .create();
    doThrow(failure("start denied")).when(domains.get(2)).create();
    doAnswer(
            call -> {
              queued.countDown();
              return null;
            })
        .when(domains.get(3))
        .create();

    Throwable thrown = catchThrowable(() -> harmonia.reconcile(2));

    if (error) assertThat(thrown).isInstanceOf(IllegalStateException.class).hasCause(unexpected);
    else assertThat(thrown).isSameAs(unexpected);
    for (Domain d : domains.subList(1, 4)) verify(d).create();
    assertThat(report())
        .containsSubsequence(
            "[ test ]  update: 2, skipped: 1",
            "~ web-02",
            "· web-03  (update failed: start denied)",
            "~ web-04");
    assertThat(harmonia.failures()).isOne();
  }

  @Test
  void interruptedPhaseWaitsForWorkersThatFinishDespiteInterruption() throws Exception {
    CountDownLatch started = new CountDownLatch(2);
    CountDownLatch interrupted = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    for (Domain domain : planStarts(2)) {
      doAnswer(
              call -> {
                started.countDown();
                try {
                  release.await(10, SECONDS);
                } catch (InterruptedException e) {
                  interrupted.countDown();
                  assertThat(release.await(10, SECONDS)).isTrue();
                }
                return null;
              })
          .when(domain)
          .create();
    }

    FutureTask<Throwable> run =
        new FutureTask<>(
            () -> {
              Throwable failure = catchThrowable(() -> harmonia.reconcile(2));
              assertThat(Thread.currentThread().isInterrupted()).isTrue();
              return failure;
            });
    Thread caller = new Thread(run);
    caller.start();
    try {
      assertThat(started.await(10, SECONDS)).isTrue();
      caller.interrupt();
      assertThat(interrupted.await(10, SECONDS)).isTrue();
      caller.interrupt();
      assertThatThrownBy(() -> run.get(100, MILLISECONDS)).isInstanceOf(TimeoutException.class);
    } finally {
      release.countDown();
      caller.join(10_000);
    }
    assertThat(run.get(10, SECONDS))
        .isInstanceOf(IllegalStateException.class)
        .hasCauseInstanceOf(InterruptedException.class);
    assertThat(report()).containsSubsequence("[ test ]  update: 2", "~ web-01", "~ web-02");
  }

  @Test
  void interruptStopsBothWorkersPreservesCallerFlagAndPrintsCompletedDeleteWithoutCreating()
      throws Exception {
    existing("old-01", managedXml("old-01"), false);
    volume("old-01");
    CountDownLatch started = new CountDownLatch(2);
    CountDownLatch interrupted = new CountDownLatch(2);
    CountDownLatch release = new CountDownLatch(1);
    var workers = new ConcurrentLinkedQueue<Thread>();
    blockStarts(workers, started, interrupted, release);
    plan(server("web-01"), server("web-02"), server("db-01"));
    AtomicBoolean flag = new AtomicBoolean();
    FutureTask<Throwable> run =
        new FutureTask<>(
            () -> {
              Throwable failure = catchThrowable(() -> harmonia.reconcile(2));
              flag.set(Thread.currentThread().isInterrupted());
              return failure;
            });
    Thread caller = new Thread(run);
    caller.start();
    try {
      assertThat(started.await(10, SECONDS)).isTrue();
      caller.interrupt();
      assertThat(run.get(10, SECONDS))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("interrupted while applying the plan")
          .hasCauseInstanceOf(InterruptedException.class);
      assertThat(flag).isTrue();
      assertThat(interrupted.await(10, SECONDS)).isTrue();
    } finally {
      release.countDown();
      caller.join(10_000);
      for (Thread worker : workers) worker.join(10_000);
    }
    verify(connect, never()).storagePoolLookupByName(anyString());
    verify(connect, never()).domainDefineXML(anyString());
    assertThat(report())
        .containsSubsequence("[ test ]  delete: 1", "- old-01", path("old-01"))
        .doesNotContain("db-01");
  }

  private void blockStarts(
      ConcurrentLinkedQueue<Thread> workers,
      CountDownLatch started,
      CountDownLatch interrupted,
      CountDownLatch release)
      throws LibvirtException {
    for (String name : List.of("web-01", "web-02")) {
      Domain domain = stopped(name);
      doAnswer(
              call -> {
                workers.add(Thread.currentThread());
                started.countDown();
                try {
                  release.await(10, SECONDS);
                } catch (InterruptedException e) {
                  interrupted.countDown();
                  throw new AssertionError(e);
                }
                return null;
              })
          .when(domain)
          .create();
    }
  }

  @Test
  void firstUnexpectedFailureInPlanOrderWinsAfterBothWorkersFinish() throws Exception {
    var domains = planStarts(2);
    var first = new AssertionError("first");
    doThrow(first).when(domains.get(0)).create();
    doThrow(new AssertionError("second")).when(domains.get(1)).create();

    assertThatThrownBy(() -> harmonia.reconcile(2))
        .isInstanceOf(IllegalStateException.class)
        .hasCause(first);
    for (var domain : domains) verify(domain).create();
  }
}
