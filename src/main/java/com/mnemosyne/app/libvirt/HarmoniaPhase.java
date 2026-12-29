package com.mnemosyne.app.libvirt;

import com.mnemosyne.app.output.Report;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Runs a phase and merges its report blocks in plan order. */
final class HarmoniaPhase {

  private static final Logger log = LoggerFactory.getLogger(Harmonia.class);

  /** How long a finished phase waits for its workers before it reads their report blocks. */
  private static final long WORKER_STOP_WAIT_S = 30L;

  /** Numbers the phase workers, so a log line says which VM a thread was busy with. */
  private static final AtomicInteger workerCount = new AtomicInteger();

  private final String group;

  HarmoniaPhase(String group) {
    this.group = group;
  }

  /**
   * Runs one phase's entries, at most {@code parallel} of them at a time, and folds what each one
   * reported into {@code report} in the order the plan listed them.
   *
   * <p>What a worker is allowed to touch is what makes this safe, and it is worth stating: its own
   * entry, its own block of the report, and the hypervisor. Nothing else is shared but the
   * connection and the three {@code *Ops} that wrap it, none of which keeps state between calls.
   * The two pieces of the run that several entries do write to at once — the cloud-init seeds and
   * the set of VMs owed a shutdown — are concurrent collections, and neither is read until the
   * phase is over.
   *
   * <p>The report is not built as the work lands. Each entry writes into a block of its own and the
   * blocks are folded back in the plan's order afterwards, so the same inventory prints the same
   * report whether it ran one VM at a time or eight, and a disk line never turns up under somebody
   * else's VM.
   *
   * <p>{@code parallel} of 1 keeps the phase on the calling thread, with no pool and no handoff:
   * the sequential run stays exactly what it was.
   */
  <T> void phase(
      String what, Collection<T> entries, BiConsumer<T, Report> work, Report report, int parallel) {
    if (entries.isEmpty()) return;

    List<T> items = List.copyOf(entries);
    List<Report> blocks = new ArrayList<>(items.size());
    for (int i = 0; i < items.size(); i++) blocks.add(new Report());

    int workers = Math.min(Math.max(parallel, 1), items.size());
    log.debug("[ {} ] {}: {} entries, {} at a time", group, what, items.size(), workers);

    if (workers == 1) {
      try {
        for (int i = 0; i < items.size(); i++) work.accept(items.get(i), blocks.get(i));
      } finally {
        blocks.forEach(report::merge);
      }
      return;
    }

    ExecutorService pool = Executors.newFixedThreadPool(workers, HarmoniaPhase::worker);
    List<Future<?>> running = new ArrayList<>(items.size());
    try {
      for (int i = 0; i < items.size(); i++) {
        T item = items.get(i);
        Report block = blocks.get(i);
        running.add(pool.submit(() -> work.accept(item, block)));
      }
      await(running);
    } finally {
      stopWorkers(pool);
      // A worker still inside libvirt at the deadline may keep writing to its block.
      for (int i = 0; i < running.size(); i++) {
        if (running.get(i).isDone()) report.merge(blocks.get(i));
      }
    }
  }

  /**
   * Waits for every entry of a phase, including the ones queued behind a failure.
   *
   * <p>Draining all of them rather than giving up at the first is what keeps the contract: a VM
   * whose neighbour blew up is still attempted, still reported, and — because its block is only
   * read once its worker is gone — still reported correctly.
   */
  private static void await(List<Future<?>> running) {
    RuntimeException failure = null;
    for (Future<?> f : running) {
      try {
        f.get();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("interrupted while applying the plan", e);
      } catch (ExecutionException e) {
        // Nothing ordinary arrives here: an entry catches its own failure and reports it as
        // skipped. What does is a bug in this class, and it is raised once the phase is over.
        Throwable c = e.getCause();
        if (failure != null) continue;
        failure = (c instanceof RuntimeException r) ? r : new IllegalStateException(c);
      }
    }
    if (failure != null) throw failure;
  }

  /** Stops a phase's workers and waits for them, because their blocks are read straight after. */
  private static void stopWorkers(ExecutorService pool) {
    pool.shutdownNow();
    boolean interrupted = Thread.interrupted();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WORKER_STOP_WAIT_S);
    try {
      while (!pool.isTerminated()) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          log.debug("Omitting unfinished work after {}s", WORKER_STOP_WAIT_S);
          return;
        }
        try {
          pool.awaitTermination(remaining, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) Thread.currentThread().interrupt();
    }
  }

  private static Thread worker(Runnable r) {
    Thread t = new Thread(r, "mnemosyne-apply-" + workerCount.incrementAndGet());
    // Daemon for the same reason the cloud-init threads are: a worker that outlives the phase it
    // was interrupted in must not be what keeps the process alive.
    t.setDaemon(true);
    return t;
  }

  static String cause(Throwable e) {
    String msg = e.getMessage();
    return (msg == null || msg.isBlank()) ? e.getClass().getSimpleName() : msg.trim();
  }
}
