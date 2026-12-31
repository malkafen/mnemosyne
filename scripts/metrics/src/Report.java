import java.util.*;
import java.util.stream.Collectors;

final class Report {
  final String base;
  final List<Finding> findings;
  final Map<Scope, Stats> stats = new EnumMap<>(Scope.class);
  final int errors;
  final int warnings;
  final int newWarnings;

  static final class Stats {
    int files;
    final Map<Metric, Integer> maxima = new EnumMap<>(Metric.class);

    Stats() {
      for (Metric metric : Metric.values()) maxima.put(metric, 0);
    }

    void count(Reading reading) {
      Metric metric = reading.target().metric();
      if (metric == Metric.FILE_LINES) files++;
      maxima.merge(metric, reading.value(), Math::max);
    }
  }

  Report(String base, List<Reading> before, List<Reading> current) {
    this.base = base;
    for (Scope scope : Scope.values()) stats.put(scope, new Stats());
    var previous = before.stream().collect(Collectors.toMap(Reading::target, Reading::value));
    var order =
        Comparator.comparing((Reading r) -> r.target().path())
            .thenComparingInt(Reading::line)
            .thenComparing(r -> r.target().symbol())
            .thenComparing(r -> r.target().metric());
    for (Reading r : current) stats.get(Scope.of(r.target().path())).count(r);
    findings =
        current.stream()
            .filter(r -> r.value() > r.target().metric().warning)
            .sorted(order)
            .map(r -> new Finding(r, previous.get(r.target())))
            .toList();
    errors = (int) findings.stream().filter(Finding::error).count();
    warnings = findings.size() - errors;
    newWarnings = (int) findings.stream().filter(f -> !f.error() && f.fresh()).count();
  }

  String status() {
    return errors > 0 ? "FAILED" : "PASSED";
  }

  String counts() {
    return "Code metrics %s: %d errors, %d warnings (%d new or increased). Base %s."
        .formatted(status(), errors, warnings, newWarnings, base);
  }

  String summary() {
    StringBuilder table = new StringBuilder("### " + counts() + "\n\n");
    table.append("| Source | Files |");
    for (Metric metric : Metric.values()) table.append(" ").append(metric).append(" |");
    table.append("\n|---|---:|").append("---:|".repeat(Metric.values().length)).append("\n");
    stats.forEach(
        (scope, row) -> {
          table.append("| `").append(scope.root).append("` | ").append(row.files).append(" |");
          for (Metric metric : Metric.values()) {
            table.append(" ").append(row.maxima.get(metric)).append(" |");
          }
          table.append("\n");
        });
    return table + "\nMaxima per source root. See `metrics.json` for all findings.\n";
  }
}
