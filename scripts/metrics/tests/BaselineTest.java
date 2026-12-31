import java.util.List;

final class BaselineTest {
  private static final String PATH = "src/test/java/ExampleIT.java";
  private static final String BRANCHES = "if (ok) {}".repeat(10);
  private static final String CALLBACK = "() -> {" + BRANCHES + "}";

  static void run() throws Exception {
    testPolicy();
    overloads();
    callbacks();
    order();
  }

  private static void testPolicy() {
    for (Metric metric : Metric.values()) {
      var target = new Reading.Target(PATH, "C.m()", metric);
      int value = metric.error + 2;
      var row = new Reading(target, 1, value);
      boolean blocks = metric != Metric.FILE_LINES && metric != Metric.METHOD_LINES;
      MetricsTest.expect(blocks, row.exceedsLimit(null));
      MetricsTest.expect(blocks, row.exceedsLimit(value - 1));
      MetricsTest.expect(blocks, row.exceedsLimit(value - 2));
      MetricsTest.expect(false, row.exceedsLimit(value));
      MetricsTest.expect(false, row.exceedsLimit(value + 1));
    }
  }

  private static List<Reading> read(String path, String members) throws Exception {
    return Parser.parse(List.of(new Sources.File(path, "class ExampleIT {" + members + "}")));
  }

  private static void compare(String before, String after, int expected) throws Exception {
    var report = new Report("base", read(PATH, before), read(PATH, after));
    MetricsTest.expect(expected, report.errors);
  }

  private static void overloads() throws Exception {
    String method = "void work(String s) {" + BRANCHES + "}";
    String empty = "void work(int i) {}";
    compare(method + empty, "\n" + empty + method.replace("String s", "String other"), 0);
    compare(method + empty, "void work(String s) {} void work(int i) {" + BRANCHES + "}", 1);
    compare(method, method.replace("work", "other"), 1);
    compare("class A {" + method + "}", "class B {" + method + "}", 1);
    var moved = read("src/test/java/OtherIT.java", method);
    MetricsTest.expect(1, new Report("base", read(PATH, method), moved).errors);
    String methods =
        "class C {"
            + java.util.stream.IntStream.rangeClosed(0, Metric.METHODS.error)
                .mapToObj(i -> "void f" + i + "(){}")
                .reduce("", String::concat)
            + "}";
    compare(methods, methods.replace("C", "D"), 0);
    compare(methods, methods + empty, 1);
  }

  private static void callbacks() throws Exception {
    String source = "void run() { test(0, wrap(" + CALLBACK + ")); }";
    compare(source, "\n" + source, 0);
    compare(source, source.replace("test(", "check("), 1);
    compare(source, source.replace("0, ", ""), 1);
    compare(source, source.replace("run()", "run(int x)"), 1);
    compare(source, source.replace("wrap", "other"), 1);
    String construction = "void run() { new Job(" + CALLBACK + "); }";
    compare(construction, construction.replace("new Job", "Job"), 1);
    String field = "Runnable first = " + CALLBACK + ";";
    compare(field, field.replace("first", "second"), 1);
    String assign = "void run() { this.a = " + CALLBACK + "; }";
    compare(assign, assign.replace("this.a", "this.b"), 1);
    String repeat = "void run() { use(" + CALLBACK + "); use(() -> {}); }";
    compare(repeat, "void run() { use(() -> {}); use(" + CALLBACK + "); }", 1);
    compare(repeat, "void run() { other(() -> {}); use(" + CALLBACK + "); }", 0);
  }

  private static void order() throws Exception {
    String source = "void work() {" + BRANCHES + "}";
    var files =
        List.of(
            new Sources.File("src/test/java/Z.java", "class Z {" + source + "}"),
            new Sources.File(PATH, "class ExampleIT {" + source + "}"));
    var report = new Report("base", List.of(), Parser.parse(files));
    MetricsTest.expect(PATH, report.findings.get(0).reading().target().path());
  }
}
