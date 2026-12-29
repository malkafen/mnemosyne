package com.mnemosyne.app.sandbox;

import static java.lang.ProcessBuilder.Redirect.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.io.IOException;
import java.lang.ProcessBuilder.Redirect;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;

class GuestProcessTest {
  static Stream<Arguments> streams() {
    return Stream.of(
        Arguments.of(GuestProcess.STREAM, INHERIT, INHERIT, INHERIT),
        Arguments.of(GuestProcess.SETUP, PIPE, DISCARD, INHERIT),
        Arguments.of(GuestProcess.BATCH, PIPE, INHERIT, INHERIT),
        Arguments.of(GuestProcess.PROBE, PIPE, DISCARD, DISCARD),
        Arguments.of(GuestProcess.RESTORE, PIPE, PIPE, DISCARD));
  }

  @ParameterizedTest
  @MethodSource("streams")
  void configuresStreamsBeforeStartingAndClosesOnStartFailure(
      GuestProcess mode, Redirect stdin, Redirect stdout, Redirect stderr) throws Exception {
    var failure = new IOException("start failed");
    try (var transports =
        mockConstruction(
            GuestTransport.class, (t, context) -> when(t.start(any())).thenThrow(failure))) {
      var command = List.of("guest-command", "argument with spaces");
      assertThatThrownBy(() -> mode.run(command, Duration.ofSeconds(1))).isSameAs(failure);
      var transport = transports.constructed().get(0);
      var builder = ArgumentCaptor.forClass(ProcessBuilder.class);
      verify(transport).start(builder.capture());
      verify(transport).close();
      assertThat(builder.getValue().command()).isEqualTo(command);
      assertThat(builder.getValue().redirectInput()).isEqualTo(stdin);
      assertThat(builder.getValue().redirectOutput()).isEqualTo(stdout);
      assertThat(builder.getValue().redirectError()).isEqualTo(stderr);
    }
  }
}
