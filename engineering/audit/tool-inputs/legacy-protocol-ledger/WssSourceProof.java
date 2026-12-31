package com.aoo.tools.ledger;

import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.tools.ToolProvider;

/** Parse the production provider and the registered action using javac's syntax tree. */
public final class WssSourceProof {
    private record Decl(CompilationUnitTree unit, ClassTree type) {
        String qualify(String name) {
            if (name.contains(".")) return name;
            var imports = unit.getImports().stream().filter(i -> !i.isStatic())
                    .map(i -> i.getQualifiedIdentifier().toString()).filter(i -> i.endsWith("." + name)).toList();
            if (imports.size() > 1) throw new IllegalArgumentException("ambiguous class");
            return imports.isEmpty() ? unit.getPackageName() + "." + name : imports.getFirst();
        }
    }

    private static Decl declaration(Path source, String name) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new javax.tools.DiagnosticCollector<javax.tools.JavaFileObject>();
        try (var files = compiler.getStandardFileManager(diagnostics, null, null)) {
            var task = (JavacTask) compiler.getTask(null, files, diagnostics,
                    List.of("--release", "25", "-proc:none"), null, files.getJavaFileObjects(source));
            var unit = task.parse().iterator().next();
            if (diagnostics.getDiagnostics().stream().anyMatch(d -> d.getKind() == javax.tools.Diagnostic.Kind.ERROR))
                throw new IllegalArgumentException("invalid production source");
            var found = unit.getTypeDecls().stream().filter(ClassTree.class::isInstance).map(ClassTree.class::cast)
                    .filter(t -> (unit.getPackageName() + "." + t.getSimpleName()).equals(name)).toList();
            if (found.size() != 1) throw new IllegalArgumentException("production owner missing or ambiguous");
            return new Decl(unit, found.getFirst());
        }
    }

    private static List<ExpressionTree> slots(ClassTree provider) {
        var result = new ArrayList<ExpressionTree>();
        for (var member : provider.getMembers()) {
            if (!(member instanceof MethodTree m) || !m.getName().contentEquals("create")
                    || m.getParameters().size() != 5 || m.getBody() == null) continue;
            for (var statement : m.getBody().getStatements()) {
                if (statement instanceof ReturnTree r && r.getExpression() instanceof NewClassTree n
                        && n.getIdentifier().toString().equals("Runtime") && n.getArguments().size() > 3)
                    result.add(n.getArguments().get(3));
            }
        }
        return result;
    }

    private static List<String> arms(ClassTree type, String method, String selector, String action) {
        var results = new ArrayList<String>();
        for (var member : type.getMembers()) {
            if (!(member instanceof MethodTree m) || !m.getName().contentEquals(method) || m.getBody() == null
                    || m.getBody().getStatements().size() != 1
                    || !(m.getBody().getStatements().getFirst() instanceof ReturnTree r)
                    || !(r.getExpression() instanceof SwitchExpressionTree sw)) continue;
            ExpressionTree key = sw.getExpression();
            while (key instanceof ParenthesizedTree p) key = p.getExpression();
            if (!(key instanceof IdentifierTree id) || !id.getName().contentEquals(selector)) continue;
            for (var arm : sw.getCases()) {
                var body = arm.getBody();
                if (!(body instanceof MethodInvocationTree) && !(body instanceof ConditionalExpressionTree c
                        && c.getTrueExpression() instanceof MethodInvocationTree && c.getFalseExpression() instanceof MethodInvocationTree)) continue;
                for (var label : arm.getLabels()) {
                    if (label instanceof ConstantCaseLabelTree c && c.getConstantExpression() instanceof LiteralTree lit
                            && action.equals(lit.getValue())) results.add(body.toString());
                }
            }
        }
        return results;
    }

    private static void call(Path path, String ownerName, String method, String expression, String nextMethod) throws Exception {
        long matches = 0;
        for (var member : declaration(path, ownerName).type().getMembers()) {
            if (!(member instanceof MethodTree m) || !m.getName().contentEquals(method) || m.getBody() == null) continue;
            var matchesInMethod = new ArrayList<String>();
            new TreeScanner<Void, Void>() {
                @Override public Void visitClass(ClassTree tree, Void unused) { return null; }
                @Override public Void visitMethodInvocation(MethodInvocationTree tree, Void unused) {
                    String name = tree.getMethodSelect() instanceof MemberSelectTree select
                            ? select.getIdentifier().toString() : tree.getMethodSelect().toString();
                    if (tree.toString().equals(expression) && (nextMethod.isEmpty() || nextMethod.equals(name)))
                        matchesInMethod.add(expression);
                    return super.visitMethodInvocation(tree, unused);
                }
            }.scan(m.getBody(), null);
            matches += matchesInMethod.size();
        }
        if (matches != 1) throw new IllegalStateException("missing or ambiguous production call in " + ownerName + "." + method);
    }

    // Follow direct return expressions from the real provider, including factory wrappers.
    private static void verifySlot(String[] args) throws Exception {
        var location = declaration(Path.of(args[1]), args[2]);
        var candidates = slots(location.type());
        if (candidates.size() != 1 || !candidates.getFirst().toString().equals(args[3]))
            throw new IllegalArgumentException("non-room provider slot mismatch");
        ExpressionTree expr = candidates.getFirst();
        boolean knownAction = args[0].equals("slot-for");
        for (int i = knownAction ? 7 : 5; i < args.length; i += 2) {
            if (!(expr instanceof MethodInvocationTree invocation)
                    || !(invocation.getMethodSelect() instanceof MemberSelectTree ref))
                throw new IllegalArgumentException("expected factory invocation");
            ExpressionTree target = ref.getExpression();
            String factory = target instanceof NewClassTree n ? n.getIdentifier().toString() : target.toString();
            String qualified = location.qualify(factory);
            if (!qualified.equals(args[i + 1])) throw new IllegalArgumentException("different production factory");
            Decl definition = declaration(Path.of(args[i]), qualified);
            var methods = definition.type().getMembers().stream().filter(MethodTree.class::isInstance)
                    .map(MethodTree.class::cast).filter(m -> m.getName().contentEquals(ref.getIdentifier())
                            && m.getParameters().size() == invocation.getArguments().size() && m.getBody() != null).toList();
            if (methods.size() != 1) throw new IllegalArgumentException("ambiguous factory return");
            MethodTree method = methods.getFirst();
            if (method.getBody().getStatements().size() != 1
                    || !(method.getBody().getStatements().getFirst() instanceof ReturnTree returned))
                throw new IllegalArgumentException("unsupported factory body");
            if (knownAction && returned.getExpression() instanceof LambdaExpressionTree lambda) {
                expr = forwardedArgument(method, invocation, lambda, args[5], args[6]);
                // The expression passed to the decorator belongs to its caller's imports.
            } else {
                expr = returned.getExpression();
                location = definition;
            }
        }
        if (!(expr instanceof NewClassTree n) || !location.qualify(n.getIdentifier().toString()).equals(args[4]))
            throw new IllegalArgumentException("unassembled reader");
    }

    // Recognize the routing decorator that handles one (message, action) pair locally.
    // Every other pair returns immediately to the supplied dispatcher with the same two arguments.
    private static ExpressionTree forwardedArgument(MethodTree method, MethodInvocationTree factory,
            LambdaExpressionTree lambda, String requestedMessage, String requestedAction) {
        if (lambda.getParameters().size() != 2 || !(lambda.getBody() instanceof BlockTree body)
                || body.getStatements().isEmpty() || !(body.getStatements().getFirst() instanceof IfTree branch)
                || !(strip(branch.getCondition()) instanceof BinaryTree guard)
                || guard.getKind() != Tree.Kind.CONDITIONAL_OR
                || !(branch.getThenStatement() instanceof ReturnTree early)
                || !(early.getExpression() instanceof MethodInvocationTree call)
                || !(call.getMethodSelect() instanceof MemberSelectTree receiver)
                || !receiver.getIdentifier().contentEquals("dispatch")
                || !(receiver.getExpression() instanceof IdentifierTree delegate))
            throw new IllegalArgumentException("unsupported dispatcher forward");
        String identity = lambda.getParameters().getFirst().getName().toString();
        String frame = lambda.getParameters().getLast().getName().toString();
        if (!call.getArguments().stream().map(Object::toString).toList().equals(List.of(identity, frame)))
            throw new IllegalArgumentException("different forwarded frame");
        var terms = List.of(guard.getLeftOperand(), guard.getRightOperand());
        String message = excludedLiteral(terms, frame + ".msgId()");
        String action = excludedLiteral(terms, frame + ".body().get(\"action\")");
        if (message.equals(requestedMessage) && action.equals(requestedAction))
            throw new IllegalArgumentException("row is handled by the outer dispatcher");
        for (int i = 0; i < method.getParameters().size(); i++) {
            if (method.getParameters().get(i).getName().contentEquals(delegate.getName()))
                return factory.getArguments().get(i);
        }
        throw new IllegalArgumentException("forwarded dispatcher is not a factory parameter");
    }

    private static String excludedLiteral(List<? extends ExpressionTree> terms, String accessor) {
        for (ExpressionTree term : terms) {
            if (strip(term) instanceof UnaryTree not && not.getKind() == Tree.Kind.LOGICAL_COMPLEMENT
                    && strip(not.getExpression()) instanceof MethodInvocationTree equal
                    && equal.getMethodSelect() instanceof MemberSelectTree method
                    && method.getIdentifier().contentEquals("equals")
                    && method.getExpression() instanceof LiteralTree literal && literal.getValue() instanceof String value
                    && equal.getArguments().size() == 1 && equal.getArguments().getFirst().toString().equals(accessor))
                return value;
        }
        throw new IllegalArgumentException("unrecognized forwarded message or action");
    }

    private static ExpressionTree strip(ExpressionTree expression) {
        while (expression instanceof ParenthesizedTree p) expression = p.getExpression();
        return expression;
    }

    private static void alternatives(ExpressionTree test, List<String> terms) {
        test = strip(test);
        if (test instanceof BinaryTree b && b.getKind() == Tree.Kind.CONDITIONAL_OR) {
            alternatives(b.getLeftOperand(), terms);
            alternatives(b.getRightOperand(), terms);
        } else {
            terms.add(test.toString());
        }
    }

    // Match the early fallback guard for a set-backed dispatcher. Membership
    // mentioned in a comment, a helper, or an unrelated statement is insufficient.
    private static boolean guarded(ClassTree type, String method, String check, String msg) {
        int matches = 0;
        for (var member : type.getMembers()) {
            if (!(member instanceof MethodTree m) || !m.getName().contentEquals(method) || m.getBody() == null
                    || m.getBody().getStatements().isEmpty()
                    || !(m.getBody().getStatements().getFirst() instanceof IfTree branch)
                    || !(branch.getThenStatement() instanceof ReturnTree r)
                    || !(r.getExpression() instanceof MethodInvocationTree forward)
                    || !forward.getMethodSelect().toString().endsWith(".dispatch")) continue;
            var terms = new ArrayList<String>();
            alternatives(branch.getCondition(), terms);
            String parameter = m.getParameters().getLast().getName().toString();
            String variable = check.substring(check.indexOf('(') + 1, check.length() - 1);
            String read = "!(" + parameter + ".body().get(\"action\") instanceof String " + variable + ")";
            String message = "!" + parameter + ".msgId().equals(\"" + msg + "\")";
            if (terms.contains(read) && terms.contains(message) && terms.contains("!" + check)) matches++;
        }
        return matches == 1;
    }

    public static void main(String[] args) throws Exception {
        if (args[0].equals("slot") || args[0].equals("slot-for")) { verifySlot(args); return; }
        ClassTree type = declaration(Path.of(args[1]), args[2]).type();
        if (args[3].equals("switch")) {
            if (!arms(type, args[4], args[5], args[6]).equals(List.of(args[7])))
                throw new IllegalStateException("exact action switch differs");
        } else if (args[3].equals("set")) {
            var hits = new ArrayList<String>();
            for (var member : type.getMembers()) {
                if (!(member instanceof VariableTree f) || !f.getName().contentEquals(args[5])
                        || !(f.getInitializer() instanceof MethodInvocationTree init)
                        || !init.getMethodSelect().toString().equals("Set.of")) continue;
                for (var value : init.getArguments()) {
                    if (!(value instanceof LiteralTree l) || !(l.getValue() instanceof String s))
                        throw new IllegalStateException("nonliteral action set");
                    if (s.equals(args[6])) hits.add(s);
                }
            }
            if (!hits.equals(List.of(args[6]))) throw new IllegalStateException("exact action missing in set");
            if (!args[7].matches(java.util.regex.Pattern.quote(args[5]) + "\\.contains\\([a-zA-Z_$][a-zA-Z_$0-9]*\\)"))
                throw new IllegalStateException("unsupported action-set membership check");
            if (!guarded(type, args[4], args[7], args[8]))
                throw new IllegalStateException("set does not guard this WSS request");
        } else throw new IllegalArgumentException("unknown registration form");
        for (int i = 9; i < args.length; i += 5)
            call(Path.of(args[i]), args[i + 1], args[i + 2], args[i + 3], args[i + 4]);
    }
}
