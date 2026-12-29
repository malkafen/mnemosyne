package com.mnemosyne.app.sandbox;

import static com.mnemosyne.app.sandbox.SandboxCli.COMMAND_HELP;
import static com.mnemosyne.app.sandbox.SandboxCli.event;

import com.mnemosyne.app.sandbox.SandboxCli.Creation;
import java.util.*;
import picocli.CommandLine.*;

final class SandboxExecutionCommands {
  private SandboxExecutionCommands() {}

  @Command(
      name = "exec",
      description = "Run a command on one guest or a session.",
      footer = COMMAND_HELP)
  static final class Exec extends SandboxCli.Subcommand {
    @Parameters(index = "0", arity = "0..1", paramLabel = "ID")
    String id;

    @Option(
        names = "--name",
        paramLabel = "LABEL",
        description = "Select one guest by unique role instead of ID.")
    String name;

    @Option(
        names = "--session",
        paramLabel = "SESSION",
        description =
            "Run in parallel on this profile's session instead of ID. No stdin. Returns a JSON array with exit codes and bounded output.")
    String session;

    @Override
    public Integer call() throws Exception {
      var command = cli.requireCommand();
      if ((id == null ? 0 : 1) + (name == null ? 0 : 1) + (session == null ? 0 : 1) != 1)
        throw new IllegalArgumentException("Pass one ID, --name LABEL or --session SESSION");
      if (session != null) Lease.checkSession(session);
      if (name != null) SandboxProfile.checkName("--name", name);
      if (id != null) Lease.uuid(id);
      try (var s = cli.service()) {
        if (session != null) return new SessionExec(s, command).run(session);
        var l = s.store.runningGuest(name == null ? id : SandboxLab.resolve(s.list(), name));
        return s.guest(l).exec(command, s.remaining(l));
      }
    }
  }

  @Command(
      name = "job-start",
      description = "Start a background guest command with closed stdin.",
      footer = "Append -- COMMAND [ARG...]. Arguments including @file are literal.")
  static final class JobStart extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Override
    public Integer call() throws Exception {
      var command = cli.requireCommand();
      return GuestJob.start(id, command).run(cli);
    }
  }

  @Command(name = "job-status", description = "Read the background job state and exit code.")
  static final class JobStatus extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Parameters(index = "1", paramLabel = "JOB")
    String job;

    @Override
    public Integer call() throws Exception {
      return new GuestJob(id, job, "status", List.of()).run(cli);
    }
  }

  @Command(name = "job-logs", description = "Read bounded stdout and stderr for a guest job.")
  static final class JobLogs extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Parameters(index = "1", paramLabel = "JOB")
    String job;

    @Override
    public Integer call() throws Exception {
      return new GuestJob(id, job, "logs", List.of()).run(cli);
    }
  }

  @Command(name = "job-result", description = "Wait for a job and return its output and exit code.")
  static final class JobResult extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Parameters(index = "1", paramLabel = "JOB")
    String job;

    @Override
    public Integer call() throws Exception {
      return new GuestJob(id, job, "result", List.of()).run(cli);
    }
  }

  @Command(
      name = "forward",
      description = "Forward a local loopback TCP port to the guest until timeout or lease expiry.")
  static final class Forward extends SandboxCli.Subcommand {
    @Parameters(index = "0", paramLabel = "ID")
    String id;

    @Option(
        names = "--guest-port",
        required = true,
        paramLabel = "PORT",
        description = "Guest loopback service port.")
    int port;

    @Option(
        names = "--local-port",
        paramLabel = "PORT",
        description = "Local loopback port (default: guest port).")
    Integer local;

    @Override
    public Integer call() throws Exception {
      var forward = new GuestForward(id, local == null ? port : local, port);
      try (var service = cli.service()) {
        var lease = service.store.runningGuest(id);
        return forward.run(service.guest(lease), service.remaining(lease));
      }
    }
  }

  @Command(
      name = "run",
      description = "Provision one guest, run a command and clean up.",
      footer = COMMAND_HELP)
  static final class Run extends SandboxCli.Subcommand {
    @Mixin Creation shape;

    @Option(
        names = "--keep-on-failure",
        description = "Retain the guest on failure until expiry and garbage collection.")
    boolean keep;

    @Override
    public Integer call() throws Exception {
      var command = cli.requireCommand();
      var p = SandboxProfile.load(cli.file);
      var recipe = shape.recipe();
      var request = new SandboxService.Request(shape.os, shape.resolve(p), 1, null);
      try (var s = cli.service(p)) {
        var l = s.lock(() -> s.provision(request, false).get(0));
        boolean success = false;
        try {
          s.ready(l);
          if (recipe != null) recipe.install(s, l);
          event("ready", l);
          int code = s.guest(l).exec(command, s.remaining(l));
          success = code == 0;
          return code;
        } finally {
          if (success || !keep)
            s.lock(
                () -> {
                  s.removeAfterRun(l);
                  return null;
                });
          else event("retained", l);
        }
      }
    }
  }

  @Command(
      name = "agent",
      description = "Run a coding agent in a sandbox. Read the prompt from stdin.")
  static final class Agent extends SandboxCli.Subcommand {
    @Mixin SandboxAgent agent;

    @Override
    public Integer call() throws Exception {
      return agent.run(cli);
    }
  }
}
