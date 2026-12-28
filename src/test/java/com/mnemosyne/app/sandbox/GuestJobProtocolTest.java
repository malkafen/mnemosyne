package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GuestJobProtocolTest {
  private static final String ID = SandboxCliTest.L.id();
  private static final String JOB = "c".repeat(32);
  private final GuestJob result = new GuestJob(ID, JOB, "result", List.of());

  private ObjectNode report() {
    return new ObjectMapper()
        .createObjectNode()
        .put("id", ID)
        .put("job", JOB)
        .put("status", "finished")
        .put("exitCode", 0)
        .put("stdout", "")
        .put("stderr", "")
        .put("stdoutTruncated", false)
        .put("stderrTruncated", false);
  }

  private SessionExec.Result reply(int status, String data, boolean truncated) {
    return new SessionExec.Result(ID, null, status, data, "", truncated, false, null);
  }

  private int send(GuestJob job, ObjectNode response) throws Exception {
    return job.report(reply(0, response.toString(), false));
  }

  @ParameterizedTest
  @ValueSource(strings = {"started", "running", "unknown", "finished"})
  void incompleteOrUnexpectedStatesCannotBeFinalResults(String status) {
    var response = report().put("status", status).putNull("exitCode");
    assertThatThrownBy(() -> send(result, response)).isInstanceOf(IOException.class);
  }

  @Test
  void invalidExitCodesCannotBeCoercedToSuccess() {
    for (var response :
        List.of(
            report().put("exitCode", 256),
            report().put("exitCode", -1),
            report().put("exitCode", 0.1),
            report().put("exitCode", "0"),
            report().put("exitCode", false),
            report().put("status", "timed_out")))
      assertThatThrownBy(() -> send(result, response)).isInstanceOf(IOException.class);
  }

  @Test
  void bindsReplyToTheJobAndValidatesBothLogs() {
    for (var response :
        List.of(
            report().put("id", "sb-" + "a".repeat(32)),
            report().put("job", "0".repeat(32)),
            report().put("stdoutTruncated", 1),
            report().put("stderr", 1),
            report().put("stderr", "a".repeat(65537)),
            report().put("unexpected", "field")))
      assertThatThrownBy(() -> send(result, response)).isInstanceOf(IOException.class);
    assertThatThrownBy(() -> send(new GuestJob(ID, JOB, "status", List.of()), report()))
        .isInstanceOf(IOException.class);
    assertThatThrownBy(() -> send(new GuestJob(ID, JOB, "start", List.of("true")), report()))
        .isInstanceOf(IOException.class);
  }

  @Test
  void malformedOutputsAreRejectedWithoutIncludingGuestDataInErrors() {
    for (var response :
        List.of(
            "private-output",
            "",
            "null",
            report() + " {}",
            report().toString().replace("\"exitCode\":0", "\"exitCode\":7,\"exitCode\":0")))
      assertThatThrownBy(() -> result.report(reply(0, response, false)))
          .isInstanceOf(IOException.class)
          .hasMessage("Invalid guest job response");
  }

  @Test
  void distinguishesMissingJobsFromQueryTimeoutsAndTransportErrors() {
    assertThatThrownBy(() -> result.report(reply(3, "", false)))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("Unknown job");
    assertThatThrownBy(() -> result.report(reply(4, "", false)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("Timed out");
    for (var code : List.of(125, 255))
      assertThatThrownBy(() -> result.report(reply(code, "", false)))
          .isInstanceOf(IOException.class)
          .hasMessageContaining("exit " + code);
    assertThatThrownBy(() -> result.report(reply(0, report().toString(), true)))
        .isInstanceOf(IOException.class)
        .hasMessageContaining("too large");
  }

  @Test
  void validTerminalCodesHaveDifferentMeaningForLogsAndResult() throws Exception {
    assertThat(send(result, report().put("exitCode", 255))).isEqualTo(255);
    assertThat(send(result, report().put("status", "interrupted").putNull("exitCode"))).isOne();
    assertThat(send(new GuestJob(ID, JOB, "logs", List.of()), report().put("exitCode", 255)))
        .isZero();
  }
}
