package com.mnemosyne.app.model;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.exc.InvalidFormatException;
import com.fasterxml.jackson.databind.type.LogicalType;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import java.io.File;
import java.io.IOException;
import java.util.List;
import org.yaml.snakeyaml.LoaderOptions;

final class InventoryReader {
  private InventoryReader() {}

  static List<Mnemon> read(String path) throws IOException {
    LoaderOptions loaderOptions = new LoaderOptions();
    loaderOptions.setAllowDuplicateKeys(false);
    ObjectMapper mapper =
        new ObjectMapper(YAMLFactory.builder().loaderOptions(loaderOptions).build());
    mapper
        .coercionConfigFor(LogicalType.Integer)
        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail);
    // An empty `servers:` scalar represents a group with no VMs.
    mapper
        .coercionConfigFor(LogicalType.Map)
        .setCoercion(CoercionInputShape.EmptyString, CoercionAction.AsEmpty);

    List<Mnemon> mnemones = readYaml(path, mapper);
    if (mnemones == null || mnemones.isEmpty()) {
      throw new IllegalArgumentException("Inventory is empty or defines no groups: " + path);
    }
    return mnemones;
  }

  private static List<Mnemon> readYaml(String path, ObjectMapper mapper) throws IOException {
    try (JsonParser parser = mapper.createParser(new File(path))) {
      List<Mnemon> mnemones = mapper.readerForListOf(Mnemon.class).readValue(parser);
      rejectSecondDocument(parser);
      return mnemones;
    } catch (JsonMappingException e) {
      rethrowMappingError(e);
      throw e;
    }
  }

  private static void rejectSecondDocument(JsonParser parser) throws IOException {
    if (parser.nextToken() != null) {
      throw new IllegalArgumentException(
          "Inventory contains a second YAML document - use one list of groups");
    }
  }

  private static void rethrowMappingError(JsonMappingException error) {
    if (error.getPath().isEmpty()) return;
    var field = error.getPath().get(error.getPath().size() - 1);
    if (field.getFrom() instanceof Server && "cpuMode".equals(field.getFieldName()))
      throw new IllegalArgumentException(fieldPath(error) + " " + CpuMode.REQUIREMENT);
    if (error instanceof InvalidFormatException format
        && format.getValue() instanceof Number
        && (format.getTargetType() == int.class || format.getTargetType() == long.class))
      throw new IllegalArgumentException(integerFieldError(format));
  }

  private static String fieldPath(JsonMappingException error) {
    StringBuilder path = new StringBuilder("inventory");
    for (var part : error.getPath()) {
      if (part.getFieldName() == null) path.append('[').append(part.getIndex()).append(']');
      else path.append('.').append(part.getFieldName());
    }
    return path.toString();
  }

  private static String integerFieldError(InvalidFormatException error) {
    String unit =
        switch (error.getPath().get(error.getPath().size() - 1).getFieldName()) {
          case "cpu" -> " vCPUs";
          case "ram" -> " MiB";
          case "disk", "size" -> " GiB";
          default -> "";
        };
    return fieldPath(error) + " must be a whole number" + (unit.isEmpty() ? "" : " of" + unit);
  }
}
