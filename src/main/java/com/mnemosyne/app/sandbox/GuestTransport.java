package com.mnemosyne.app.sandbox;

import java.io.IOException;

/** Owns a guest process until normal completion, timeout or JVM shutdown. */
final class GuestTransport implements AutoCloseable {
  private final Thread hook = new Thread(this::cancel, "guest-transport-shutdown");
  private Process process;

  // A signal between process creation and hook registration would orphan the SSH client.
  synchronized Process start(ProcessBuilder builder) throws IOException {
    Runtime.getRuntime().addShutdownHook(hook);
    process = builder.start();
    return process;
  }

  private synchronized void cancel() {
    if (process == null) return;
    try {
      GuestProcess.stop(process);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Override
  public void close() throws InterruptedException {
    try {
      if (process != null) GuestProcess.stop(process);
    } finally {
      try {
        Runtime.getRuntime().removeShutdownHook(hook);
      } catch (IllegalStateException shuttingDown) {
        // The JVM has already started the hook.
      }
    }
  }
}
