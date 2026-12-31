import com.sun.source.tree.*;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePathScanner;
import java.util.ArrayList;
import java.util.List;

final class Analyzer extends TreePathScanner<Void, String> {
  private final CompilationUnitTree unit;
  private final SourcePositions positions;
  private final String source;
  private final Symbols symbols = new Symbols();
  private final List<Reading> readings = new ArrayList<>();
  private int methods;

  private record Site(String symbol, int line) {}

  Analyzer(CompilationUnitTree unit, SourcePositions positions, String source) {
    this.unit = unit;
    this.positions = positions;
    this.source = source;
  }

  List<Reading> measure() {
    scan(unit, "");
    Site file = new Site("<file>", 1);
    add(file, Metric.FILE_LINES, Math.toIntExact(source.lines().count()));
    add(file, Metric.METHODS, methods);
    return readings;
  }

  @Override
  public Void visitClass(ClassTree tree, String owner) {
    String name = tree.getSimpleName().toString();
    if (name.isEmpty()) name = "<anonymous>";
    return super.visitClass(tree, symbols.unique(owner.isEmpty() ? name : owner + "." + name));
  }

  @Override
  public Void visitMethod(MethodTree tree, String owner) {
    methods++;
    String name = symbols.method(owner, tree);
    // javac copies record components from before the declaration into compact constructors.
    long parameters = tree.getParameters().stream().filter(p -> start(p) >= start(tree)).count();
    Site site = new Site(name, line(declarationStart(tree)));
    add(site, Metric.PARAMETERS, Math.toIntExact(parameters));
    measureBody(site, end(tree), tree.getBody());
    return super.visitMethod(tree, name);
  }

  @Override
  public Void visitLambdaExpression(LambdaExpressionTree tree, String owner) {
    String name = symbols.lambda(owner, getCurrentPath());
    Site site = new Site(name, line(start(tree)));
    add(site, Metric.PARAMETERS, tree.getParameters().size());
    measureBody(site, end(tree), tree.getBody());
    return super.visitLambdaExpression(tree, name);
  }

  private void measureBody(Site site, int end, Tree body) {
    add(site, Metric.METHOD_LINES, line(end - 1) - site.line() + 1);
    if (body == null) return;
    Flow flow = new Flow();
    flow.scan(body, 0);
    add(site, Metric.NESTING, flow.nesting);
    add(site, Metric.COMPLEXITY, flow.complexity);
  }

  private void add(Site site, Metric metric, int value) {
    String path = unit.getSourceFile().getName();
    readings.add(new Reading(new Reading.Target(path, site.symbol(), metric), site.line(), value));
  }

  private int declarationStart(MethodTree tree) {
    int offset = start(tree);
    for (AnnotationTree annotation : tree.getModifiers().getAnnotations()) {
      if (offset != start(annotation)) break;
      offset = skipTrivia(end(annotation));
    }
    return offset;
  }

  private int skipTrivia(int offset) {
    while (true) {
      while (Character.isWhitespace(source.charAt(offset))) offset++;
      if (source.startsWith("/*", offset)) {
        offset = source.indexOf("*/", offset + 2) + 2;
      } else if (source.startsWith("//", offset)) {
        offset = lineEnd(offset);
      } else {
        return offset;
      }
    }
  }

  private int lineEnd(int offset) {
    while (source.charAt(offset) != '\n' && source.charAt(offset) != '\r') offset++;
    return offset;
  }

  private int line(int offset) {
    return Math.toIntExact(unit.getLineMap().getLineNumber(offset));
  }

  private int start(Tree tree) {
    return Math.toIntExact(positions.getStartPosition(unit, tree));
  }

  private int end(Tree tree) {
    return Math.toIntExact(positions.getEndPosition(unit, tree));
  }
}
