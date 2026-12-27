package com.mnemosyne.app.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.mnemosyne.app.exception.TemplateException;
import com.mnemosyne.app.model.Server.Seed;
import java.io.File;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Builds the cloud-init seed and its YAML documents. */
final class ServerCloudInit {
  private final Server server;

  ServerCloudInit(Server server) {
    this.server = server;
  }

  Seed buildSeed() {
    return new Seed(
        server.getName(),
        server.requireInit().token(),
        buildMetaData(),
        server.buildUserDataYaml(),
        server.buildNetworkConfigYaml());
  }

  private String buildMetaData() {
    try {
      Map<String, Object> yaml = loadYamlTemplate(server.getTemplates().getMetaDataTmpl());
      yaml.put("instance-id", server.getId());
      yaml.put("local-hostname", server.getName());
      return yamlMapper().writeValueAsString(yaml);
    } catch (IOException e) {
      throw new TemplateException(
          "Failed to build meta-data YAML for '" + server.getName() + "'", e);
    }
  }

  String buildUserDataYaml() {
    Map<String, Object> phoneHome = new LinkedHashMap<>();
    phoneHome.put("url", server.seedUrl() + "phone-home");
    phoneHome.put("post", List.of("instance_id", "hostname", "fqdn"));
    phoneHome.put("tries", 10);

    try {
      Map<String, Object> yaml = loadYamlTemplate(server.getTemplates().getUserDataTmpl());
      yaml.put("hostname", server.getName());
      yaml.put("fqdn", server.getName());
      yaml.put("phone_home", phoneHome);

      /* Map<String, Object> network = (Map<String, Object>) yaml.get("network");
      Map<String, Object> ethernets = (Map<String, Object>) network.get("ethernets");
      Map<String, Object> enp1s0 = (Map<String, Object>) ethernets.get("enp1s0");
      enp1s0.put("addresses", List.of(this.ip));
      enp1s0.put("gateway4", this.gateway); */
      return "#cloud-config\n" + yamlMapper().writeValueAsString(yaml);
    } catch (IOException e) {
      throw new TemplateException(
          "Failed to build user-data YAML for '" + server.getName() + "'", e);
    }
  }

  String buildNetworkConfigYaml() {
    String tmpl = server.getTemplates().getNetworkConfigTmpl();
    try {
      Map<String, Object> yaml = loadYamlTemplate(tmpl);
      Map<String, Object> ethernets = requireMap(yaml, "ethernets", tmpl);
      Map<String, Object> vif0 = requireMap(ethernets, "vif0", tmpl);
      vif0.put("addresses", List.of(server.getIp()));
      if (server.getGateway() == null) vif0.remove("gateway4");
      else vif0.put("gateway4", server.getGateway());
      return yamlMapper().writeValueAsString(yaml);
    } catch (IOException e) {
      throw new TemplateException(
          "Failed to build network-config YAML for '" + server.getName() + "'", e);
    }
  }

  @SuppressWarnings("unchecked")
  private Map<String, Object> requireMap(Map<String, Object> parent, String key, String tmpl) {
    Object value = parent.get(key);
    if (value == null) {
      throw new TemplateException(
          "Malformed network-config template '"
              + tmpl
              + "': missing '"
              + key
              + "' for '"
              + server.getName()
              + "'");
    }
    if (!(value instanceof Map)) {
      throw new TemplateException(
          "Malformed network-config template '"
              + tmpl
              + "': '"
              + key
              + "' must be a mapping for '"
              + server.getName()
              + "'");
    }
    return (Map<String, Object>) value;
  }

  private static ObjectMapper yamlMapper() {
    return new ObjectMapper(new YAMLFactory());
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> loadYamlTemplate(String path) throws IOException {
    Map<String, Object> yaml = yamlMapper().readValue(new File(path), Map.class);
    if (yaml == null) throw new IOException("Expected a YAML mapping in template '" + path + "'");
    return yaml;
  }
}
