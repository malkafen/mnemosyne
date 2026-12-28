package com.mnemosyne.app.sandbox;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class McpStdioIT {
  @Test
  void packagedCliKeepsStdoutFramedWithDebugLogsAndStopsAtEof(@TempDir Path temp) throws Exception {
    var props = new Properties();
    try (var input = getClass().getResourceAsStream("/mnemosyne.properties")) {
      props.load(input);
    }
    String version = props.getProperty("version");
    var stdout = temp.resolve("stdout");
    var stderr = temp.resolve("stderr");
    var process =
        new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dlogging.level.root=DEBUG",
                "-jar",
                "target/mnemosyne-" + version + ".jar",
                "sandbox",
                "mcp",
                "--profile",
                SandboxCliTest.FILE)
            .redirectOutput(stdout.toFile())
            .redirectError(stderr.toFile())
            .start();
    try {
      try (var input = process.outputWriter(UTF_8)) {
        input.write(
            """
            {"id":"init","jsonrpc":"2.0","method":"initialize","params":{"protocolVersion":"2025-11-25","clientInfo":{"name":"agent","version":"1"},"capabilities":{}}}
            {"jsonrpc":"2.0","method":"notifications/initialized"}
            {"id":1,"jsonrpc":"2.0","method":"tools/list"}
            {"id":2,"jsonrpc":"2.0","method":"tools/call","params":{"name":"sandbox_inspect","arguments":{"id":"invalid"}}}
            {"id":3,"jsonrpc":"2.0","method":"ping"}
            """);
      }
      assertThat(process.waitFor(15, TimeUnit.SECONDS)).isTrue();
      assertThat(process.exitValue()).isZero();
      var lines = Files.readAllLines(stdout);
      assertThat(lines).hasSize(4);
      var mapper = new ObjectMapper();
      assertThat(mapper.readTree(lines.get(0)).at("/result/serverInfo/version").asText())
          .isEqualTo(version);
      assertThat(mapper.readTree(lines.get(1)).at("/result/tools")).hasSize(8);
      assertThat(mapper.readTree(lines.get(2)).at("/result/isError").asBoolean()).isTrue();
      assertThat(mapper.readTree(lines.get(3)).path("result").isObject()).isTrue();
    } finally {
      GuestProcess.stop(process);
    }
  }
}
