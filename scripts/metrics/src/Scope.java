import java.util.Set;

enum Scope {
  MAIN("src/main/java", false),
  TEST("src/test/java", true),
  TOOL("scripts/metrics/src", false),
  TOOL_TEST("scripts/metrics/tests", true);

  private static final Set<String> EXCLUDED =
      Set.of("generated", "generated-sources", "generated-test-sources", "vendor", "third_party");

  final String root;
  final boolean tests;

  Scope(String root, boolean tests) {
    this.root = root;
    this.tests = tests;
  }

  static Scope of(String path) {
    for (Scope scope : values()) {
      if (path.startsWith(scope.root + "/")) return scope;
    }
    throw new IllegalArgumentException("Unknown source root for " + path);
  }

  static boolean includes(String path) {
    if (!path.endsWith(".java")) return false;
    for (String component : path.split("/")) {
      if (EXCLUDED.contains(component)) return false;
    }
    return true;
  }
}
