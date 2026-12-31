record Reading(Target target, int line, int value) {
  record Target(String path, String symbol, Metric metric) {}

  boolean exceedsLimit(Integer previous) {
    if (value <= target.metric().error) return false;
    if (!Scope.of(target.path()).tests) return true;
    return target.metric().blocksTests() && (previous == null || value > previous);
  }
}
