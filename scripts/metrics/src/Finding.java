import java.util.Locale;

record Finding(Reading reading, Integer previous) {
  Metric metric() {
    return reading.target().metric();
  }

  boolean error() {
    return reading.exceedsLimit(previous);
  }

  boolean fresh() {
    return previous == null || reading.value() > previous;
  }

  int limit() {
    if (Scope.of(reading.target().path()).tests && !metric().blocksTests()) return metric().warning;
    return reading.value() > metric().error ? metric().error : metric().warning;
  }

  String severity() {
    return error() ? "ERROR" : "WARNING";
  }

  String message() {
    String was = previous == null ? "" : " (was " + previous + " on base)";
    return "%s: %s = %d exceeds limit %d%s. %s"
        .formatted(
            reading.target().symbol(),
            metric().label,
            reading.value(),
            limit(),
            was,
            metric().advice());
  }

  String format(boolean actions) {
    String path = reading.target().path();
    if (actions) {
      String property = escape(path).replace(":", "%3A").replace(",", "%2C");
      return "::%s file=%s,line=%d::%s"
          .formatted(
              severity().toLowerCase(Locale.ROOT), property, reading.line(), escape(message()));
    }
    return "%s %s:%d: %s".formatted(severity(), path, reading.line(), message());
  }

  static String escape(String text) {
    return text.replace("%", "%25").replace("\r", "%0D").replace("\n", "%0A");
  }
}
