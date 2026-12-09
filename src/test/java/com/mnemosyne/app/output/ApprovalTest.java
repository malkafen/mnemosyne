package com.mnemosyne.app.output;

import static org.assertj.core.api.Assertions.assertThat;

import com.mnemosyne.app.output.Approval.Outcome;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

/** A plan is applied on a typed "yes" or --auto-approve, and on nothing else. */
@DisplayName("Approval of the plan")
public class ApprovalTest {

  @Test
  void yesApproves_andTheOperatorIsAsked() {
    AtomicReference<String> asked = new AtomicReference<>();
    Outcome outcome =
        Approval.ask(
            false,
            prompt -> {
              asked.set(prompt);
              return "yes";
            });
    assertThat(outcome).isEqualTo(Outcome.APPROVED);
    assertThat(asked).hasValue(Approval.PROMPT);
  }

  @Test
  void surroundingSpaceIsIgnored() {
    assertThat(Approval.ask(false, p -> "  yes \n")).isEqualTo(Outcome.APPROVED);
  }

  @ParameterizedTest
  @NullSource
  @ValueSource(strings = {"", "y", "Y", "YES", "Yes", "no", "yes please"})
  void anythingElseDeclines(String answer) {
    assertThat(Approval.ask(false, p -> answer)).isEqualTo(Outcome.DECLINED);
  }

  @Test
  void withoutATerminal_theRunIsRefused() {
    assertThat(Approval.ask(false, null)).isEqualTo(Outcome.NO_TERMINAL);
  }

  @Test
  void autoApproveAsksNobody() {
    assertThat(
            Approval.ask(
                true,
                p -> {
                  throw new AssertionError("asked despite --auto-approve");
                }))
        .isEqualTo(Outcome.AUTO_APPROVED);
    assertThat(Approval.ask(true, null)).isEqualTo(Outcome.AUTO_APPROVED);
  }
}
