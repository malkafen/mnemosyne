import com.sun.source.util.JavacTask;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import javax.tools.*;

final class Parser {
  static List<Reading> parse(List<Sources.File> files) throws IOException {
    JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
    if (compiler == null) throw new IOException("Run metrics with JDK 17");
    List<String> errors = new ArrayList<>();
    DiagnosticListener<JavaFileObject> diagnostics =
        d -> {
          if (d.getKind() == Diagnostic.Kind.ERROR) {
            String path = d.getSource() == null ? "javac" : d.getSource().getName();
            errors.add(path + ":" + d.getLineNumber() + ": " + d.getMessage(Locale.ROOT));
          }
        };
    try (var manager =
        compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8)) {
      var options = List.of("--release", "17", "-proc:none");
      var task = (JavacTask) compiler.getTask(null, manager, diagnostics, options, null, files);
      var units = task.parse();
      if (!errors.isEmpty()) throw new IOException(String.join("\n", errors));
      var positions = Trees.instance(task).getSourcePositions();
      List<Reading> readings = new ArrayList<>();
      for (var unit : units) {
        String source = unit.getSourceFile().getCharContent(false).toString();
        readings.addAll(new Analyzer(unit, positions, source).measure());
      }
      return readings;
    }
  }
}
