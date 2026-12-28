package com.mnemosyne.app.sandbox;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

final class PendingPins {
  private PendingPins() {}

  static void cleanup(Path stateDir, String id) throws IOException {
    if (Files.notExists(stateDir, LinkOption.NOFOLLOW_LINKS)) return;
    try (var files = Files.newDirectoryStream(stateDir, id + "-*.pending")) {
      for (Path file : files) {
        if (file.getFileName().toString().matches(id + "-[0-9]+[.]pending")
            && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
          removeAbandonedPin(file);
        }
      }
    }
  }

  static FileChannel open(Path file) throws IOException {
    return FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
  }

  private static void removeAbandonedPin(Path file) throws IOException {
    try (var channel = open(file);
        var lock = channel.tryLock()) {
      if (lock != null) Files.deleteIfExists(file);
    } catch (NoSuchFileException | OverlappingFileLockException concurrentProbe) {
      // The probe has already removed its file or still owns the lock in this JVM.
    }
  }
}
