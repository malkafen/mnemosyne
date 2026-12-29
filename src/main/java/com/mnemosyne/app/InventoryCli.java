package com.mnemosyne.app;

import com.mnemosyne.app.config.Config;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;
import picocli.CommandLine.Model.OptionSpec;
import picocli.CommandLine.ParameterException;

final class InventoryCli {
  private static final Logger log = LoggerFactory.getLogger(Mnemosyne.class);

  private InventoryCli() {}

  static Config parse(String[] args) {
    Config config = new Config();
    Config.EnvDefaults env = new Config.EnvDefaults(System::getenv);
    CommandLine cmd = new CommandLine(config).setDefaultValueProvider(env);

    try {
      cmd.parseArgs(args);
    } catch (ParameterException e) {
      // A bad value nobody typed is otherwise reported as if it had been an argument.
      String variable = env.source(e.getArgSpec());
      cmd.getErr().println(e.getMessage() + (variable == null ? "" : " (from " + variable + ")"));
      e.getCommandLine().usage(cmd.getErr());
      System.exit(cmd.getCommandSpec().exitCodeOnInvalidInput());
      return null;
    }

    if (cmd.isUsageHelpRequested() || cmd.isVersionHelpRequested()) {
      if (cmd.isUsageHelpRequested()) cmd.usage(cmd.getOut());
      else cmd.printVersionHelp(cmd.getOut());
      return null;
    }

    if (!valid(config, cmd, env)) return null;
    if (config.isVerbose()) {
      enableDebugLogging();
      logSettings(cmd, env);
    }

    return config;
  }

  private static boolean valid(Config config, CommandLine cmd, Config.EnvDefaults env) {
    if (config.getParallel() < 1) {
      invalid(cmd, env, "--parallel", "must be at least 1");
      return false;
    }

    if (config.getHttpPort() < 1 || config.getHttpPort() > 65535) {
      invalid(cmd, env, "--http-port", "must be between 1 and 65535");
      return false;
    }

    if (config.getInitTimeout() < 1 || config.getInitTimeout() > 1440) {
      invalid(cmd, env, "--init-timeout", "must be between 1 and 1440 minutes");
      return false;
    }

    return true;
  }

  /** Refuses a value out of range, naming the variable it came from when nobody typed it. */
  private static void invalid(CommandLine cmd, Config.EnvDefaults env, String option, String rule) {
    String variable = env.source(cmd.getCommandSpec().findOption(option));
    cmd.getErr()
        .println(option + " " + rule + (variable == null ? "" : " (from " + variable + ")"));
    System.exit(cmd.getCommandSpec().exitCodeOnInvalidInput());
  }

  private static void logSettings(CommandLine cmd, Config.EnvDefaults env) {
    for (OptionSpec o : cmd.getCommandSpec().options()) {
      if (o.usageHelp() || o.versionHelp()) continue;
      String variable = env.source(o);
      String source =
          cmd.getParseResult().hasMatchedOption(o)
              ? "command line"
              : variable != null ? variable : "default";
      log.debug("Setting {} = {} ({})", o.longestName(), o.getValue(), source);
    }
  }

  private static void enableDebugLogging() {
    org.slf4j.Logger root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME);
    if (root instanceof ch.qos.logback.classic.Logger logbackRoot) {
      logbackRoot.setLevel(ch.qos.logback.classic.Level.DEBUG);
    }
  }
}
