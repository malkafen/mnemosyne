package com.mnemosyne.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.config.Config;
import com.mnemosyne.app.http.CloudInitServer;
import com.mnemosyne.app.libvirt.Hypervisor;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.libvirt.Connect;
import org.libvirt.Domain;
import org.libvirt.LibvirtException;
import org.mockito.MockedStatic;
import picocli.CommandLine;

class MnemosyneTest {
  @TempDir Path directory;

  private Config plan(String servers) throws Exception {
    Path inventory = directory.resolve("servers.yml");
    Files.writeString(
        inventory,
        """
        - {group: lab, host: hv01.example.com, user: deploy, port: 22, servers: %1$s}
        - {group: lab, host: 192.0.2.10, user: deploy, port: 22, servers: %1$s}
        """
            .formatted(servers));
    Config config = new Config();
    new CommandLine(config).parseArgs("--plan", "--key", "/key", "-f", inventory.toString());
    return config;
  }

  private Connect host(String uuid) throws Exception {
    Connect connection = mock(Connect.class);
    when(connection.getHostName()).thenReturn("hv01");
    when(connection.getCapabilities())
        .thenReturn("<capabilities><host><uuid>" + uuid + "</uuid></host></capabilities>");
    when(connection.listAllDomains(0)).thenReturn(new Domain[0]);
    return connection;
  }

  private int runPlan(Connect first, Connect second, String servers) throws Exception {
    try (MockedStatic<Hypervisor> hypervisor = mockStatic(Hypervisor.class);
        MockedStatic<CloudInitServer> cloud = mockStatic(CloudInitServer.class)) {
      hypervisor
          .when(() -> Hypervisor.connect("deploy", "/key", "hv01.example.com", 22, false))
          .thenReturn(first);
      hypervisor
          .when(() -> Hypervisor.connect("deploy", "/key", "192.0.2.10", 22, false))
          .thenReturn(second);
      int result = new Mnemosyne().run(plan(servers));
      cloud.verify(() -> CloudInitServer.start(anyInt()), never());
      return result;
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void rejectsAnotherInventoryDocumentBeforeConnecting(boolean preview) throws Exception {
    Path inventory = directory.resolve("servers.yml");
    Files.writeString(
        inventory,
        """
        - {group: lab, host: hv.example.com, user: deploy, port: 22, key: /key, servers: {}}
        ---
        - {group: lab, servers: {web: {cpu: 1, ram: 512, ip: 192.0.2.20/24}}}
        """);
    Config config = new Config();
    new CommandLine(config).parseArgs("-f", inventory.toString(), "--plan=" + preview);

    try (MockedStatic<Hypervisor> hypervisor = mockStatic(Hypervisor.class)) {
      assertThatThrownBy(() -> new Mnemosyne().run(config))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("second YAML document")
          .hasMessageContaining("one list of groups");
      hypervisor.verifyNoInteractions();
    }
  }

  @Test
  void repeatedLabelsCannotHideTwoConnectionsToOneHost() throws Exception {
    Connect first = host("a");
    Connect second = host("a");
    assertThatThrownBy(() -> runPlan(first, second, "{}"))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("reach the same hypervisor");
    verify(first, never()).listAllDomains(anyInt());
    verify(second, never()).listAllDomains(anyInt());
    verify(first).close();
    verify(second).close();
  }

  @Test
  void repeatedLabelsOnDifferentHostsStillPlanBoth() throws Exception {
    Connect first = host("a");
    Connect second = host("b");
    assertThat(runPlan(first, second, "{}")).isZero();
    verify(first).listAllDomains(0);
    verify(second).listAllDomains(0);
    verify(first).close();
    verify(second).close();
  }

  @Test
  void repeatedLabelsDoNotUndercountBlockedGroups() throws Exception {
    Connect first = host("a");
    Connect second = host("b");
    for (Connect connection : List.of(first, second)) {
      when(connection.storagePoolLookupByName("default")).thenThrow(mock(LibvirtException.class));
      when(connection.networkLookupByName("default")).thenThrow(mock(LibvirtException.class));
    }
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    PrintStream stdout = System.out;
    try {
      System.setOut(new PrintStream(output, true, StandardCharsets.UTF_8));
      assertThatThrownBy(
              () -> runPlan(first, second, "{web: {cpu: 1, ram: 512, ip: 192.0.2.20/24}}"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("preflight failed");
    } finally {
      System.setOut(stdout);
    }
    assertThat(output.toString(StandardCharsets.UTF_8)).contains("2 of 2 group(s)");
  }
}
