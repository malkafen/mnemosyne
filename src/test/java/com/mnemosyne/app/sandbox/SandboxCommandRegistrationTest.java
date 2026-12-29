package com.mnemosyne.app.sandbox;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import picocli.CommandLine;

class SandboxCommandRegistrationTest {

  @Test
  void labAndTaskLeadTheCommandListFollowedByTheOtherCommandsInHelpOrder() {
    var commands = new CommandLine(new SandboxCli()).getSubcommands();

    assertThat(commands.keySet())
        .containsExactly(
            "up",
            "task",
            "acquire",
            "agent",
            "capabilities",
            "copy",
            "create",
            "destroy",
            "doctor",
            "down",
            "exec",
            "extend",
            "forward",
            "gc",
            "inspect",
            "job-logs",
            "job-result",
            "job-start",
            "job-status",
            "list",
            "mcp",
            "patch",
            "place",
            "prepare",
            "pull",
            "reset",
            "restore",
            "run",
            "snapshot",
            "snapshots",
            "sync",
            "wait",
            "warm");
  }
}
