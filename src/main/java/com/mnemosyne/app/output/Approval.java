package com.mnemosyne.app.output;

import java.io.Console;

/**
 * The operator's go-ahead for a plan that changes something.
 *
 * <p>Only a typed {@code yes} counts. A run with no terminal to ask on — CI, cron, {@code docker
 * run} without {@code -t} — is refused unless it says {@code --auto-approve}, so that a plan nobody
 * read is never applied by default.
 */
public final class Approval {

  /** How the run was let through, or why it was not. */
  public enum Outcome {
    APPROVED,
    AUTO_APPROVED,
    DECLINED,
    NO_TERMINAL
  }

  /** What the operator is asked on the terminal. */
  public static final String PROMPT = "Apply this plan? Only 'yes' is accepted: ";

  @FunctionalInterface
  public interface Terminal {
    /** The operator's answer, or null at end of input (Ctrl+D). */
    String ask(String prompt);
  }

  private Approval() {}

  /** Asks the operator on the process's own terminal, if it has one. */
  public static Outcome ask(boolean autoApprove) {
    return ask(autoApprove, interactiveConsole());
  }

  /**
   * Asks {@code terminal}, or refuses when it is null, unless {@code autoApprove} was given.
   *
   * @param terminal the operator's terminal, null when the process has none
   */
  public static Outcome ask(boolean autoApprove, Terminal terminal) {
    if (autoApprove) return Outcome.AUTO_APPROVED;
    if (terminal == null) return Outcome.NO_TERMINAL;
    String answer = terminal.ask(PROMPT);
    return answer != null && answer.trim().equals("yes") ? Outcome.APPROVED : Outcome.DECLINED;
  }

  private static Terminal interactiveConsole() {
    Console console = System.console();
    if (console == null || !isTerminal(console)) return null;
    return prompt -> {
      String answer = console.readLine("%n%s", prompt);
      if (answer == null) console.printf("%n");
      return answer;
    };
  }

  /**
   * From JDK 22 on, {@link System#console()} is returned for redirected streams too, and only
   * {@code Console.isTerminal()}, added there, tells a terminal apart. Before 22 a non-null console
   * is a terminal.
   */
  private static boolean isTerminal(Console console) {
    try {
      return (boolean) Console.class.getMethod("isTerminal").invoke(console);
    } catch (ReflectiveOperationException e) {
      return true;
    }
  }
}
