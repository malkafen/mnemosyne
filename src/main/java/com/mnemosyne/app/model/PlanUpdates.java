package com.mnemosyne.app.model;

import com.mnemosyne.app.model.Plan.DiskShrink;
import com.mnemosyne.app.model.Plan.Reservation;
import com.mnemosyne.app.model.Plan.Update;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

final class PlanUpdates {
  private PlanUpdates() {}

  static Map<String, DomainState> pendingInit(List<DomainState> inInventory) {
    return inInventory.stream()
        .filter(d -> d.init() != null && d.init().isPending())
        .collect(Collectors.toMap(DomainState::serverId, d -> d, (a, b) -> a, TreeMap::new));
  }

  static Map<String, String> unknownInit(List<DomainState> inInventory) {
    return inInventory.stream()
        .filter(d -> d.init() == null || !d.init().isKnown())
        .collect(
            Collectors.toMap(
                DomainState::serverId, PlanUpdates::unknownInitReason, (a, b) -> a, TreeMap::new));
  }

  private static String unknownInitReason(DomainState d) {
    if (d.init() == null)
      return "has no <mnem:init>, so whether it was ever initialized cannot be told";
    return "has an unknown init state '" + d.init().state() + "' in <mnem:init>";
  }

  static Map<String, List<String>> notes(List<Update> matched) {
    return matched.stream()
        .filter(u -> !u.notes().isEmpty())
        .collect(
            Collectors.toMap(u -> u.server().getId(), Update::notes, (a, b) -> a, TreeMap::new));
  }

  static Map<String, List<DiskShrink>> shrinks(List<Update> matched) {
    return matched.stream()
        .filter(u -> !u.shrinks().isEmpty())
        .collect(
            Collectors.toMap(u -> u.server().getId(), Update::shrinks, (a, b) -> a, TreeMap::new));
  }

  static Map<String, Update> toUpdate(List<Update> matched, Map<String, Reservation> reserved) {
    return matched.stream()
        .filter(u -> !reserved.containsKey(u.server().getId()))
        .filter(Update::actionable)
        .collect(Collectors.toMap(u -> u.actual().serverId(), u -> u, (a, b) -> a, TreeMap::new));
  }
}
