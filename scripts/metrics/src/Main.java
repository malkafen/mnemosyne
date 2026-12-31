import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Locale;

final class Main {
  private static final Path OUTPUT = Path.of("target/metrics.json");
  private static final boolean ACTIONS = "true".equals(System.getenv("GITHUB_ACTIONS"));

  public static void main(String[] args) {
    Locale.setDefault(Locale.ROOT);
    int exit = 1;
    try {
      Files.createDirectories(OUTPUT.getParent());
      String base = Sources.resolve(System.getenv().getOrDefault("METRICS_BASE", "origin/main"));
      var before = baseline(base);
      var current = Parser.parse(Sources.workingTree());
      Report report = new Report(base, before, current);
      Files.writeString(OUTPUT, Json.report(report));
      report.findings.stream()
          .filter(f -> f.error() || f.fresh())
          .forEach(f -> System.out.println(f.format(ACTIONS)));
      summary(report.summary());
      System.out.println(report.counts());
      if (report.errors == 0) exit = 0;
    } catch (Exception | AssertionError | LinkageError | StackOverflowError failure) {
      failed(failure);
    }
    System.out.println("Report: " + OUTPUT + ". Recheck locally: scripts/metrics/check");
    System.exit(exit);
  }

  private static List<Reading> baseline(String base) throws IOException, InterruptedException {
    try {
      return Parser.parse(Sources.base(base));
    } catch (IOException error) {
      throw new IOException("Cannot analyze base " + base + ": " + error.getMessage(), error);
    }
  }

  private static void summary(String text) throws IOException {
    String path = System.getenv("GITHUB_STEP_SUMMARY");
    if (path != null)
      Files.writeString(Path.of(path), text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
  }

  private static void failed(Throwable cause) {
    String detail = cause instanceof IOException ? cause.getMessage() : cause.toString();
    String message = "Code metrics FAILED: " + detail;
    System.err.println(ACTIONS ? "::error::" + Finding.escape(message) : message);
    try {
      Files.writeString(OUTPUT, "{\"status\":\"FAILED\",\"error\":" + Json.quote(message) + "}\n");
      summary("### Code metrics FAILED\n\nSee the check log for diagnostics.\n");
    } catch (IOException error) {
      System.err.println("Cannot write metrics report: " + error);
    }
  }
}
