import static com.sun.source.tree.Tree.Kind.*;

import com.sun.source.tree.*;
import com.sun.source.util.TreeScanner;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

final class Flow extends TreeScanner<Void, Integer> {
  private static final Set<Tree.Kind> DECISIONS =
      EnumSet.of(
          IF,
          FOR_LOOP,
          ENHANCED_FOR_LOOP,
          WHILE_LOOP,
          DO_WHILE_LOOP,
          CONDITIONAL_EXPRESSION,
          CATCH,
          CONDITIONAL_AND,
          CONDITIONAL_OR);
  private static final Set<Tree.Kind> NESTED =
      EnumSet.of(
          IF,
          FOR_LOOP,
          ENHANCED_FOR_LOOP,
          WHILE_LOOP,
          DO_WHILE_LOOP,
          CONDITIONAL_EXPRESSION,
          SWITCH,
          SWITCH_EXPRESSION,
          TRY,
          SYNCHRONIZED);

  int complexity = 1;
  int nesting;

  @Override
  public Void scan(Tree tree, Integer depth) {
    if (tree == null || tree instanceof LambdaExpressionTree || tree instanceof ClassTree)
      return null;
    if (DECISIONS.contains(tree.getKind())) complexity++;
    if (NESTED.contains(tree.getKind())) depth++;
    nesting = Math.max(nesting, depth);
    return super.scan(tree, depth);
  }

  @Override
  public Void visitIf(IfTree tree, Integer depth) {
    scan(tree.getCondition(), depth);
    scan(tree.getThenStatement(), depth);
    var other = tree.getElseStatement();
    scan(other, other instanceof IfTree ? depth - 1 : depth);
    return null;
  }

  @Override
  public Void visitSwitch(SwitchTree tree, Integer depth) {
    countBranches(tree.getCases());
    return super.visitSwitch(tree, depth);
  }

  @Override
  public Void visitSwitchExpression(SwitchExpressionTree tree, Integer depth) {
    countBranches(tree.getCases());
    return super.visitSwitchExpression(tree, depth);
  }

  private void countBranches(List<? extends CaseTree> cases) {
    boolean counted = false;
    for (CaseTree branch : cases) {
      if (!counted && !branch.getExpressions().isEmpty()) {
        complexity++;
        counted = true;
      }
      // javac emits a separate empty case for each stacked colon label.
      if (branch.getCaseKind() == CaseTree.CaseKind.RULE || !branch.getStatements().isEmpty()) {
        counted = false;
      }
    }
  }
}
