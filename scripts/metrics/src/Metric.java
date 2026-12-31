enum Metric {
  FILE_LINES("Lines per file", 300, 500),
  METHODS("Methods per file", 15, 20),
  METHOD_LINES("Lines per method", 30, 50),
  PARAMETERS("Parameters", 3, 5),
  NESTING("Nesting depth", 2, 3),
  COMPLEXITY("Cyclomatic complexity", 7, 10);

  final String label;
  final int warning;
  final int error;

  Metric(String label, int warning, int error) {
    this.label = label;
    this.warning = warning;
    this.error = error;
  }

  String advice() {
    return switch (this) {
      case FILE_LINES -> "Move a separate responsibility to another file.";
      case METHODS -> "Extract a cohesive group of methods into a class.";
      case METHOD_LINES -> "Extract a step into a named helper.";
      case PARAMETERS -> "Group related inputs in a value object.";
      case NESTING -> "Use a guard clause or extract the inner block.";
      case COMPLEXITY -> "Extract a decision or simplify a condition.";
    };
  }

  boolean blocksTests() {
    return this != FILE_LINES && this != METHOD_LINES;
  }
}
