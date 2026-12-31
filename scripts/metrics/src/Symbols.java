import com.sun.source.tree.*;
import com.sun.source.util.TreePath;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

final class Symbols {
  private final Map<String, Integer> occurrences = new HashMap<>();

  String unique(String name) {
    int count = occurrences.merge(name, 1, Integer::sum);
    return count == 1 ? name : name + "#" + count;
  }

  String method(String owner, MethodTree method) {
    String types =
        method.getParameters().stream()
            .map(parameter -> parameter.getType().toString())
            .collect(Collectors.joining(", "));
    return unique(owner + "." + method.getName() + "(" + types + ")");
  }

  String lambda(String owner, TreePath path) {
    String name = ".lambda";
    for (TreePath parent = path.getParentPath(); parent != null; parent = parent.getParentPath()) {
      Tree node = parent.getLeaf();
      if (node instanceof MethodTree
          || node instanceof LambdaExpressionTree
          || node instanceof ClassTree) {
        break;
      }
      name = context(node, path.getLeaf()) + name;
      path = parent;
    }
    return unique(owner + name);
  }

  private String context(Tree parent, Tree child) {
    if (parent instanceof MethodInvocationTree call) {
      return argument(call.getMethodSelect().toString(), call.getArguments(), child);
    }
    if (parent instanceof NewClassTree call) {
      return argument("new " + call.getIdentifier(), call.getArguments(), child);
    }
    if (parent instanceof AssignmentTree assignment)
      return ".assign(" + assignment.getVariable() + ")";
    if (parent instanceof VariableTree variable) return ".assign(" + variable.getName() + ")";
    return "";
  }

  private String argument(String name, List<? extends ExpressionTree> arguments, Tree child) {
    int index = arguments.indexOf(child);
    return index < 0 ? "" : ".call(" + name + ", arg" + (index + 1) + ")";
  }
}
