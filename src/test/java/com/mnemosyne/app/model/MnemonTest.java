package com.mnemosyne.app.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.*;

import com.mnemosyne.app.config.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
public class MnemonTest {
  Mnemon mnemon = new Mnemon();

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      textBlock =
          """
      [null] | Inventory group at index 0 is null
      '[{group: hv01, key: /keys/hv01, servers: {web: null}}]' | Server 'web' in group 'hv01' is null
      '[{group: hv01, key: /keys/hv01, servers: {web: {extraDisks: [null]}}}]' | Server 'web' in group 'hv01' has a null entry in extraDisks
      """)
  void loadMnemones_rejectsNullEntries(String yaml, String message, @TempDir Path directory)
      throws IOException {
    Path inventory = directory.resolve("servers.yml");
    Files.writeString(inventory, yaml);
    Config config = mock(Config.class);
    when(config.getServersPath()).thenReturn(inventory.toString());

    assertThatThrownBy(() -> Mnemon.loadMnemones(config))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageStartingWith(message);
  }

  @Test
  void loadMnemones_returnsCorrectGroupsAndServers() throws IOException {
    // Arrange
    Config config = mock(Config.class);
    String testFile = getClass().getClassLoader().getResource("test-servers.yml").getPath();
    when(config.getServersPath()).thenReturn(testFile);

    // Act
    List<Mnemon> result = Mnemon.loadMnemones(config);

    // Assert
    assertThat(result).hasSize(3);
    assertThat(result.get(0).getServers()).hasSize(2);
    assertThat(result.get(1).getServers()).hasSize(1);
    assertThat(result.get(2).getServers()).hasSize(2);
  }

  @Test
  void loadMnemones_extraDiskWithoutAPool_inheritsTheServersOwn() throws IOException {
    // A VM's disks stay together unless one is deliberately moved, and the value is filled in at
    // load time so validation and the plan both see one pool rather than a null to resolve later.
    // Arrange
    Config config = mock(Config.class);
    String testFile = getClass().getClassLoader().getResource("test-servers.yml").getPath();
    when(config.getServersPath()).thenReturn(testFile);
    // Act
    List<Mnemon> result = Mnemon.loadMnemones(config);
    Server s = result.get(0).getServers().get("core-db-test-a.example.lan");
    // Assert
    assertThat(s.getExtraDisks())
        .extracting(ExtraDisk::getName, ExtraDisk::getSize, ExtraDisk::getPool)
        .containsExactly(tuple("data", 40, "default"), tuple("logs", 50, "fast-ssd"));
  }

  @Test
  void loadMnemones_serversWithoutExtraDisks_getAnEmptyList() throws IOException {
    // Absent means none, never null: every caller iterates the list unguarded.
    // Arrange
    Config config = mock(Config.class);
    String testFile = getClass().getClassLoader().getResource("test-servers.yml").getPath();
    when(config.getServersPath()).thenReturn(testFile);
    // Act
    List<Mnemon> result = Mnemon.loadMnemones(config);
    // Assert
    assertThat(result.get(0).getServers().get("core-db-test-b.example.lan").getExtraDisks())
        .isEmpty();
  }

  @Test
  void loadMnemones_groupWithoutServers_getsAnEmptyMap() throws IOException {
    // A group may hold no VMs: it still describes the connection, and the host is brought down to
    // zero managed VMs. Whether `servers` is absent or written empty makes no difference, and
    // neither leaves a null behind for the plan to trip over.
    // Arrange
    Config config = mock(Config.class);
    String testFile =
        getClass().getClassLoader().getResource("test-servers-no-servers.yml").getPath();
    when(config.getServersPath()).thenReturn(testFile);
    // Act
    List<Mnemon> result = Mnemon.loadMnemones(config);
    // Assert
    assertThat(result).hasSize(2).allSatisfy(m -> assertThat(m.getServers()).isEmpty());
  }

  @ParameterizedTest
  @CsvSource({
    "'', /app/templates/volume.xml",
    "templates: null, /app/templates/volume.xml",
    "templates:, /app/templates/volume.xml",
    "templates: {volTmpl: custom/volume.xml}, custom/volume.xml"
  })
  void mergesServerOverridesOverGroupTemplatesOrDefaults(
      String groupTemplates, String volume, @TempDir Path directory) throws IOException {
    Path inventory = directory.resolve("servers.yml");
    Files.writeString(
        inventory,
        """
        - group: lab
          %s
          servers:
            web: {}
            worker:
              templates: {serverTmpl: custom/server.xml}
        """
            .formatted(groupTemplates));
    Config config = mock(Config.class);
    when(config.getServersPath()).thenReturn(inventory.toString());

    Mnemon group = Mnemon.loadMnemones(config).get(0);
    Templates web = group.getServers().get("web").getTemplates();
    Templates worker = group.getServers().get("worker").getTemplates();

    assertThat(web.getServerTmpl()).isEqualTo("/app/templates/server.xml");
    assertThat(worker.getServerTmpl()).isEqualTo("custom/server.xml");
    assertThat(web.getVolTmpl()).isEqualTo(volume);
    assertThat(worker.getVolTmpl()).isEqualTo(volume);
    assertThat(worker.getMetaDataTmpl()).isEqualTo("/app/templates/meta-data.yml");
  }

  @Test
  void loadMnemones_groupWithoutAKey_takesTheDefaultOne() throws IOException {
    // --key / MNEM_KEY fill in only what the inventory leaves out: a group's own key wins.
    // Arrange
    Config config = mock(Config.class);
    String testFile =
        getClass().getClassLoader().getResource("test-servers-default-key.yml").getPath();
    when(config.getServersPath()).thenReturn(testFile);
    when(config.getKey()).thenReturn("/keys/default");
    // Act
    List<Mnemon> result = Mnemon.loadMnemones(config);
    // Assert
    assertThat(result)
        .extracting(Mnemon::getKey)
        .containsExactly("/own/id_ed25519", "/keys/default");
  }
}
