import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

final class MetricsTest {
  private static int checks;

  public static void main(String[] args) throws Exception {
    thresholds();
    declarations();
    records();
    controlFlow();
    independentBodies();
    sourceSelection();
    escaping();
    BaselineTest.run();
    System.out.println("Metrics tests passed (" + checks + " assertions)");
  }

  static void expect(Object expected, Object actual) {
    if (!Objects.equals(expected, actual)) {
      throw new AssertionError("Expected " + expected + ", got " + actual);
    }
    checks++;
  }

  private static List<Reading> analyze(String code) throws Exception {
    return Parser.parse(List.of(new Sources.File("src/main/java/Example.java", code)));
  }

  private static Reading find(List<Reading> rows, String symbol, Metric metric) {
    return rows.stream()
        .filter(r -> r.target().symbol().equals(symbol) && r.target().metric() == metric)
        .findFirst()
        .orElseThrow(() -> new AssertionError(symbol + " " + metric + " missing in " + rows));
  }

  private static void thresholds() throws Exception {
    String rules = Files.readString(Path.of("AGENTS.md"));
    for (Metric metric : Metric.values()) {
      String row = "| %s | %d | %d |".formatted(metric.label, metric.warning, metric.error);
      expect(true, rules.contains(row));
      checkThreshold(metric, metric.warning, "OK");
      checkThreshold(metric, metric.warning + 1, "WARNING");
      checkThreshold(metric, metric.error, "WARNING");
      checkThreshold(metric, metric.error + 1, "ERROR");
    }
  }

  private static void checkThreshold(Metric metric, int value, String severity) throws Exception {
    var rows = analyze(example(metric, value));
    var result = new Report("base", List.of(), rows);
    expect(value, result.stats.get(Scope.MAIN).maxima.get(metric));
    expect(severity, result.findings.isEmpty() ? "OK" : result.findings.get(0).severity());
    expect(severity.equals("ERROR") ? 1 : 0, result.errors);
  }

  private static String example(Metric metric, int value) {
    return switch (metric) {
      case FILE_LINES -> "// first\r\n" + "\r\n".repeat(value - 2) + "class C {}\r\n";
      case METHODS ->
          "class C {"
              + IntStream.range(0, value)
                  .mapToObj(i -> "void m" + i + "(){}")
                  .collect(Collectors.joining())
              + "}";
      case METHOD_LINES -> "class C { void m() {" + "\n".repeat(value - 1) + "}}";
      case PARAMETERS ->
          "class C { void m("
              + IntStream.range(0, value)
                  .mapToObj(i -> "int p" + i)
                  .collect(Collectors.joining(","))
              + ") {}}";
      case NESTING -> "class C { void m() {" + "if (a) ".repeat(value) + "{}}}";
      case COMPLEXITY -> "class C { void m() {" + "if (a) {} ".repeat(value - 1) + "}}";
    };
  }

  private static final String ANNOTATED_DECLARATIONS =
      """
        abstract class Outer {
          /** docs */
          @SuppressWarnings(
              "all") /* gap */
          @Deprecated // reason

          public abstract void many(
              Outer this, int a, int b, int c,
              int d, int e, String... args);
          class Inner {
            @Deprecated
            Inner(
                int i) {
              String text = \"""
                  } if (x) {
                  \""";
            }
          }
        }""";

  private static void declarations() throws Exception {
    var rows = analyze(ANNOTATED_DECLARATIONS);
    expect(19, find(rows, "<file>", Metric.FILE_LINES).value());
    expect(2, find(rows, "<file>", Metric.METHODS).value());
    String symbol = "Outer.many(int, int, int, int, int, String[])";
    var method = find(rows, symbol, Metric.METHOD_LINES);
    expect(7, method.line());
    expect(3, method.value());
    expect(6, find(rows, symbol, Metric.PARAMETERS).value());
    expect(1, new Report("base", List.of(), rows).errors);
    String constructor = "Outer.Inner.<init>(int)";
    expect(6, find(rows, constructor, Metric.METHOD_LINES).value());
    expect(1, find(rows, constructor, Metric.COMPLEXITY).value());
  }

  private static void records() throws Exception {
    var rows =
        analyze(
            """
        record Implicit(int a, int b) {}
        record Compact(int a, int b) {
          @Deprecated
          public Compact { if (a > b) throw new IllegalArgumentException(); }
          Compact(int x) { this(x, x); }
        }
        record Explicit(int a, int b) {
          Explicit(int a, int b) { this.a = a; this.b = b; }
        }
        """);
    expect(3, find(rows, "<file>", Metric.METHODS).value());
    expect(0, find(rows, "Compact.<init>(int, int)", Metric.PARAMETERS).value());
    expect(1, find(rows, "Compact.<init>(int)", Metric.PARAMETERS).value());
    expect(2, find(rows, "Compact.<init>(int, int)", Metric.COMPLEXITY).value());
    expect(2, find(rows, "Explicit.<init>(int, int)", Metric.PARAMETERS).value());
  }

  private static void controlFlow() throws Exception {
    flow("if (a) {} else if (b && c || d) {} else if (e) {}", 1, 6);
    flow("if (a) {} else { if (b) {} }", 2, 3);
    flow("try { if (a) {} } catch (Exception e) { if (b) {} } finally { if (c) {} }", 2, 5);
    flow("synchronized (this) { while (a) { do {} while (b); } }", 3, 3);
    flow("for (;;) { for (int i : items) { int j = a ? b : c ? d : e; } }", 4, 5);
    flow("switch (n) { case 0: case 1: break; case 2, 3: break; default: break; }", 1, 3);
    flow("int x = switch (n) { case 0, 1 -> a ? b : c; case 2 -> d; default -> e; };", 2, 4);
    flow("switch (n) { default -> { if (a) {} } }", 2, 2);
  }

  private static void flow(String body, int depth, int complexity) throws Exception {
    var rows = analyze("class C { void m() {" + body + "}}");
    expect(depth, find(rows, "C.m()", Metric.NESTING).value());
    expect(complexity, find(rows, "C.m()", Metric.COMPLEXITY).value());
  }

  private static void independentBodies() throws Exception {
    var rows =
        analyze(
            """
        class C {
          void m() {
            if (a) {
              use((x, y) -> {
                if (b && c) use(z -> z ? x : y);
              });
              class Local { void run() { while (ok) {} } }
              Object o = new Object() { void run() { if (a) {} } };
            }
          }
        }
        """);
    expect(3, find(rows, "<file>", Metric.METHODS).value());
    expect(2, find(rows, "C.m()", Metric.COMPLEXITY).value());
    expect(1, find(rows, "C.m()", Metric.NESTING).value());
    expect(2, find(rows, "C.m().Local.run()", Metric.COMPLEXITY).value());
    expect(2, find(rows, "C.m().<anonymous>.run()", Metric.COMPLEXITY).value());
    String lambda = "C.m().call(use, arg1).lambda";
    expect(2, find(rows, lambda, Metric.PARAMETERS).value());
    expect(3, find(rows, lambda, Metric.METHOD_LINES).value());
    expect(3, find(rows, lambda, Metric.COMPLEXITY).value());
    expect(2, find(rows, lambda + ".call(use, arg1).lambda", Metric.COMPLEXITY).value());
  }

  private static void sourceSelection() {
    for (String dir :
        List.of(
            "vendor", "third_party", "generated", "generated-sources", "generated-test-sources")) {
      expect(false, Scope.includes("src/test/java/" + dir + "/ExampleIT.java"));
    }
    expect(true, Scope.includes("src/test/java/GeneratedIT.java"));
    expect(true, Scope.includes("src/main/java/vendorcode/C.java"));
    expect(false, Scope.includes("src/main/java/C.java.bak"));
  }

  private static void escaping() {
    expect("\"\\u0001\\u000a\\u0009\\\\\\\"\"", Json.quote("\1\n\t\\\""));
    var key = new Reading.Target("src/test/java/A.java", "A.m(%\r\n)", Metric.COMPLEXITY);
    var finding = new Finding(new Reading(key, 17, 14), 12);
    expect(true, finding.format(true).contains("A.m(%25%0D%0A)"));
    expect(true, finding.format(false).contains("14 exceeds limit 10 (was 12 on base)"));
  }
}
