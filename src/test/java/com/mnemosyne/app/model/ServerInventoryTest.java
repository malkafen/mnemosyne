package com.mnemosyne.app.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ServerInventoryTest {
  @ParameterizedTest
  @ValueSource(
      strings = {
        "cloudInitSerial",
        "diskSource",
        "interfaceNetwork",
        "id",
        "init",
        "volPath",
        "extraVolPaths",
        "reusedVolPaths",
        "specHash"
      })
  void rejectsInternalFieldsAsUnknown(String field) {
    UnrecognizedPropertyException error =
        assertThrows(
            UnrecognizedPropertyException.class,
            () -> new YAMLMapper().readValue(field + ": abc", Server.class));

    assertThat(error.getPropertyName()).isEqualTo(field);
    assertThat(error.getKnownPropertyIds())
        .containsExactlyInAnyOrder(
            "autostart",
            "cpu",
            "disk",
            "extraDisks",
            "gateway",
            "ip",
            "launch",
            "metaUrl",
            "name",
            "network",
            "pool",
            "ram",
            "templates",
            "volLookup");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {"{}", "launch:", "launch: null", "launch: ~", "launch: ''", "launch: true"})
  void keepsTheRunningDefaultUnlessLaunchIsFalse(String yaml) throws IOException {
    assertThat(new YAMLMapper().readValue(yaml, Server.class).isLaunch()).isTrue();
  }

  @Test
  void explicitLaunchFalseRequestsShutdown() throws IOException {
    assertThat(new YAMLMapper().readValue("launch: false", Server.class).isLaunch()).isFalse();
  }

  @Test
  void treatsAnEmptyExtraDisksFieldAsNoDisks() throws IOException {
    Server server = new YAMLMapper().readValue("extraDisks:", Server.class);

    assertThat(server.getExtraDisks()).isEmpty();
  }
}
