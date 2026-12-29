package com.mnemosyne.app;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class DocumentationTest {
  @Test
  void everyGuideHasADescriptionForThePagesIndex() throws IOException {
    var docs = Path.of("docs");
    var config = new YAMLMapper().readTree(docs.resolve("_config.yml").toFile());
    var descriptions = config.path("descriptions");
    try (var pages = Files.newDirectoryStream(docs, "*.{md,html}")) {
      for (var page : pages) {
        var name = page.getFileName().toString();
        assertThat(descriptions.path(name).textValue()).as(name).isNotBlank();
      }
    }
  }

  @Test
  void repositoryIndexLinksToTheMacGuide() throws IOException {
    assertThat(Files.readString(Path.of("llms.txt")))
        .contains(
            "](https://raw.githubusercontent.com/malkafen/mnemosyne/main/docs/sandbox-macos.md)");
  }
}
