package com.mnemosyne.app.model;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** Host CPU modes that can be requested for a guest. */
public enum CpuMode {
  HOST_MODEL("host-model"),
  HOST_PASSTHROUGH("host-passthrough");

  static final String REQUIREMENT = "must be host-model or host-passthrough";

  private final String value;

  CpuMode(String value) {
    this.value = value;
  }

  @JsonCreator
  public static CpuMode parse(String value) {
    for (CpuMode mode : values()) {
      if (mode.value.equals(value)) return mode;
    }
    throw new IllegalArgumentException("cpuMode " + REQUIREMENT);
  }

  @JsonValue
  public String value() {
    return value;
  }
}
