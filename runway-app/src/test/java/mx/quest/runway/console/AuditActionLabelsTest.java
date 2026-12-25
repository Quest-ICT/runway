package mx.quest.runway.console;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;
import javax.tools.JavaCompiler;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;

/**
 * Every action the code writes to the activity log or a site's audit log has a label in English and in Spanish.
 *
 * <p>The actions are found in the sources, so a new one without a label fails here by itself: each call of the two
 * logs' writing methods is followed back to the text it passes, through constants, conditional expressions, local
 * variables, and the parameters of the methods in between. A call that cannot be followed fails the test too, rather
 * than being left out unseen.
 */
class AuditActionLabelsTest {

    /** A method that writes an action: its class, name, number of parameters, and which one is the action. */
    private record Writer(String type, String method, int arity, int action) {
    }

    /** A call and where it is. */
    private record Call(String type, MethodTree method, MethodInvocationTree tree) {
    }

    /** What writes the journals: the platform's activity log, and a site's audit log. */
    private static final Set<Writer> LOGS = Set.of(new Writer("AppActivityLog", "record", 3, 1),
            new Writer("AppActivityLog", "appendOffline", 4, 2), new Writer("SiteLogService", "audit", 4, 2),
            new Writer("SiteLogService", "auditNow", 4, 2));

    private final List<Call> calls = new ArrayList<>();
    private final Map<String, ExpressionTree> constants = new HashMap<>();
    private final Map<String, String> parents = new HashMap<>();
    /** The declared type of each field, by {@code Class.name}. */
    private final Map<String, String> fields = new HashMap<>();
    private final Set<String> actions = new TreeSet<>();
    private final Set<String> notFollowed = new TreeSet<>();

    @Test
    void everyActionTheCodeWritesHasALabelInBothLanguages() throws IOException {
        for (String module : List.of("runway-app", "runway-plugin-protection")) {
            parse(Path.of("..", module, "src", "main", "java"));
        }
        follow();

        assertThat(notFollowed).as("calls whose action this test cannot find: pass a literal, a constant or a "
                + "parameter").isEmpty();
        assertThat(actions).as("the scan sees direct literals, constants, conditionals, helpers and listeners")
                .contains("site.created", "platform.embed-host-saved", "appuser.resumed", "appuser.suspended",
                        "permissions.role-created", "login.success", "account.profile-changed", "page.review.approved",
                        "protection.ip-blocked", "api-token.issued").hasSizeGreaterThan(80);
        assertThat(unlabelled("i18n/operator-messages.properties")).as("actions without an English label").isEmpty();
        assertThat(unlabelled("i18n/operator-messages_es.properties")).as("actions without a Spanish label").isEmpty();
    }

    private Set<String> unlabelled(String bundle) throws IOException {
        Properties messages = new Properties();
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(bundle)) {
            messages.load(new InputStreamReader(in, StandardCharsets.UTF_8));
        }
        Set<String> missing = new TreeSet<>(actions);
        missing.removeIf(action -> !messages.getProperty("op.audit.action." + action, "").isBlank());
        return missing;
    }

    // --- reading the sources ---

    private void parse(Path sources) throws IOException {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        try (StandardJavaFileManager files = compiler.getStandardFileManager(null, null, StandardCharsets.UTF_8);
                Stream<Path> tree = Files.walk(sources)) {
            List<Path> java = tree.filter(p -> p.toString().endsWith(".java")).toList();
            assertThat(java).as("sources under " + sources.toAbsolutePath()).isNotEmpty();
            JavacTask task = (JavacTask) compiler.getTask(null, files, null, List.of("-proc:none"), null,
                    files.getJavaFileObjectsFromPaths(java));
            for (CompilationUnitTree unit : task.parse()) {
                new Reader().scan(unit, null);
            }
        }
    }

    private final class Reader extends TreeScanner<Void, Void> {
        private String type;
        private MethodTree method;

        @Override
        public Void visitClass(ClassTree node, Void unused) {
            String outer = type;
            type = node.getSimpleName().isEmpty() ? outer : node.getSimpleName().toString();
            if (node.getExtendsClause() != null && !node.getSimpleName().isEmpty()) {
                parents.put(type, simple(node.getExtendsClause().toString()));
            }
            super.visitClass(node, unused);
            type = outer;
            return null;
        }

        @Override
        public Void visitMethod(MethodTree node, Void unused) {
            MethodTree outer = method;
            method = node;
            super.visitMethod(node, unused);
            method = outer;
            return null;
        }

        @Override
        public Void visitVariable(VariableTree node, Void unused) {
            if (method == null && node.getType() != null) {
                fields.put(type + "." + node.getName(), simple(node.getType().toString()));
                if (node.getInitializer() != null) {
                    constants.put(type + "." + node.getName(), node.getInitializer());
                }
            }
            return super.visitVariable(node, unused);
        }

        @Override
        public Void visitMethodInvocation(MethodInvocationTree node, Void unused) {
            calls.add(new Call(type, method, node));
            return super.visitMethodInvocation(node, unused);
        }
    }

    // --- following the action back ---

    private void follow() {
        Set<Writer> seen = new HashSet<>(LOGS);
        List<Writer> pending = new ArrayList<>(LOGS);
        while (!pending.isEmpty()) {
            Writer writer = pending.removeLast();
            for (Call call : calls) {
                if (calls(call, writer)) {
                    for (Writer through : resolve(call.tree().getArguments().get(writer.action()), call, 0)) {
                        if (seen.add(through)) {
                            pending.add(through);
                        }
                    }
                }
            }
        }
    }

    private boolean calls(Call call, Writer writer) {
        if (call.tree().getArguments().size() != writer.arity()) {
            return false;
        }
        if (call.tree().getMethodSelect() instanceof IdentifierTree name) {
            return name.getName().contentEquals(writer.method())
                    && (extendsOrIs(call.type(), writer.type()) || extendsOrIs(writer.type(), call.type()));
        }
        if (call.tree().getMethodSelect() instanceof MemberSelectTree select
                && select.getIdentifier().contentEquals(writer.method())) {
            String receiver = select.getExpression().toString();
            return writer.type().equals(simple(receiver)) || writer.type().equals(typeOf(receiver, call));
        }
        return false;
    }

    private boolean extendsOrIs(String type, String ancestor) {
        for (String t = type; t != null; t = parents.get(t)) {
            if (t.equals(ancestor)) {
                return true;
            }
        }
        return false;
    }

    /** The declared type of a variable named {@code receiver} at the call: a parameter, or a field (inherited too). */
    private String typeOf(String receiver, Call call) {
        String name = receiver.startsWith("this.") ? receiver.substring(5) : receiver;
        if (call.method() != null) {
            for (VariableTree parameter : call.method().getParameters()) {
                if (parameter.getName().contentEquals(name)) {
                    return simple(parameter.getType().toString());
                }
            }
        }
        for (String t = call.type(); t != null; t = parents.get(t)) {
            if (fields.containsKey(t + "." + name)) {
                return fields.get(t + "." + name);
            }
        }
        return null;
    }

    /** Adds the actions {@code expression} can be; returns the methods it is a parameter of, to follow next. */
    private List<Writer> resolve(ExpressionTree expression, Call at, int depth) {
        List<Writer> through = new ArrayList<>();
        if (depth > 10) {
            notFollowed.add(at.type() + ": " + at.tree());
        } else if (expression instanceof LiteralTree literal && literal.getValue() instanceof String text) {
            actions.add(text);
        } else if (expression instanceof ParenthesizedTree inner) {
            through.addAll(resolve(inner.getExpression(), at, depth + 1));
        } else if (expression instanceof ConditionalExpressionTree choice) {
            through.addAll(resolve(choice.getTrueExpression(), at, depth + 1));
            through.addAll(resolve(choice.getFalseExpression(), at, depth + 1));
        } else if (expression instanceof MemberSelectTree select) {
            constant(simple(select.getExpression().toString()), select.getIdentifier().toString(), at, depth, through);
        } else if (expression instanceof IdentifierTree name) {
            identifier(name.getName().toString(), at, depth, through);
        } else {
            notFollowed.add(at.type() + ": " + at.tree());
        }
        return through;
    }

    private void identifier(String name, Call at, int depth, List<Writer> through) {
        if (at.method() != null) {
            List<? extends VariableTree> parameters = at.method().getParameters();
            for (int i = 0; i < parameters.size(); i++) {
                if (parameters.get(i).getName().contentEquals(name)) {
                    through.add(new Writer(at.type(), at.method().getName().toString(), parameters.size(), i));
                    return;
                }
            }
            List<ExpressionTree> values = new ArrayList<>();
            new TreeScanner<Void, Void>() {
                @Override
                public Void visitVariable(VariableTree node, Void unused) {
                    if (node.getName().contentEquals(name) && node.getInitializer() != null) {
                        values.add(node.getInitializer());
                    }
                    return super.visitVariable(node, unused);
                }

                @Override
                public Void visitAssignment(AssignmentTree node, Void unused) {
                    if (node.getVariable().toString().equals(name)) {
                        values.add(node.getExpression());
                    }
                    return super.visitAssignment(node, unused);
                }
            }.scan(at.method(), null);
            if (!values.isEmpty()) {
                values.forEach(value -> through.addAll(resolve(value, at, depth + 1)));
                return;
            }
        }
        constant(at.type(), name, at, depth, through);
    }

    private void constant(String type, String name, Call at, int depth, List<Writer> through) {
        for (String t = type; t != null; t = parents.get(t)) {
            ExpressionTree value = constants.get(t + "." + name);
            if (value != null) {
                through.addAll(resolve(value, at, depth + 1));
                return;
            }
        }
        notFollowed.add(at.type() + ": " + at.tree());
    }

    private static String simple(String type) {
        String raw = type.contains("<") ? type.substring(0, type.indexOf('<')) : type;
        return raw.substring(raw.lastIndexOf('.') + 1).strip();
    }
}
