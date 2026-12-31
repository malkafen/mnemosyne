import java.util.stream.Collectors;

final class Json {
  static String report(Report report) {
    String stats =
        report.stats.entrySet().stream()
            .map(e -> quote(e.getKey().root) + ":" + stats(e.getValue()))
            .collect(Collectors.joining(",\n"));
    String findings =
        report.findings.stream().map(Json::finding).collect(Collectors.joining(",\n"));
    return """
        {"status":"%s","base":%s,"errors":%d,"warnings":%d,"newWarnings":%d,
        "sources":{%s},
        "findings":[%s]}
        """
        .formatted(
            report.status(),
            quote(report.base),
            report.errors,
            report.warnings,
            report.newWarnings,
            stats,
            findings);
  }

  private static String stats(Report.Stats row) {
    String maxima =
        row.maxima.entrySet().stream()
            .map(e -> quote(e.getKey().name()) + ":" + e.getValue())
            .collect(Collectors.joining(","));
    return "{\"files\":" + row.files + ",\"maxima\":{" + maxima + "}}";
  }

  private static String finding(Finding f) {
    Reading r = f.reading();
    return """
        {"path":%s,"line":%d,"symbol":%s,"metric":"%s","value":%d,"limit":%d,\
        "previous":%s,"severity":"%s","new":%b,"advice":%s}"""
        .formatted(
            quote(r.target().path()),
            r.line(),
            quote(r.target().symbol()),
            f.metric(),
            r.value(),
            f.limit(),
            f.previous(),
            f.severity(),
            f.fresh(),
            quote(f.metric().advice()));
  }

  static String quote(String value) {
    StringBuilder out = new StringBuilder("\"");
    for (char c : value.toCharArray()) {
      if (c < ' ') {
        out.append("\\u%04x".formatted((int) c));
        continue;
      }
      if (c == '"' || c == '\\') out.append('\\');
      out.append(c);
    }
    return out.append('"').toString();
  }
}
