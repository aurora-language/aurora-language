package aurora.compiler.jvm;

import aurora.analyzer.*;
import aurora.compiler.TypeErrorException;
import aurora.parser.tree.*;
import aurora.parser.tree.decls.*;
import aurora.parser.tree.expr.*;
import aurora.parser.tree.stmt.*;
import aurora.parser.tree.util.BinaryOperator;
import aurora.parser.tree.util.UnaryOperator;

import javax.lang.model.SourceVersion;
import javax.tools.*;
import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Collectors;

/** Initial JVM backend. Emits Java 21 class files via the JDK compiler, without the Aurora VM. */
public final class JvmCompiler {
    private final Map<String, FunctionDecl> functions = new LinkedHashMap<>();
    private final Deque<Map<String, String>> scopes = new ArrayDeque<>();
    private final Map<FunctionDecl, String> functionOwners = new IdentityHashMap<>();
    private final JvmSourceMap sourceMap = new JvmSourceMap();
    private String currentReturnType = "void";
    private int temporaryId;

    public Path compile(String source, String sourceName, ModuleResolver modules,
                        Path outputDirectory, String className) throws IOException {
        if (!SourceVersion.isIdentifier(className) || SourceVersion.isKeyword(className) || className.equals("java"))
            throw new IllegalArgumentException("Invalid JVM class name: " + className);
        AnalysisResult analysis = new AuroraAnalyzer().analyze(source, sourceName, modules);
        if (analysis.hasErrors()) throw new TypeErrorException(analysis.diagnostics());
        JvmModuleGraph graph = new JvmModuleGraph(analysis.program(), modules);
        String javaSource = sourceMap.prepare(generate(graph, className));
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) throw new IllegalStateException("JVM compilation requires a Java 21 JDK (javac), not a JRE");
        Path temporary = Files.createTempDirectory("aurora-jvm-");
        try {
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            JavaFileObject unit = new SimpleJavaFileObject(URI.create("string:///" + className + ".java"), JavaFileObject.Kind.SOURCE) {
                @Override public CharSequence getCharContent(boolean ignoreEncodingErrors) { return javaSource; }
            };
            try (StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, null)) {
                boolean success = compiler.getTask(null, files, diagnostics,
                        List.of("--release", "21", "-proc:none", "-d", temporary.toString()), null, List.of(unit)).call();
                if (!success) throw new TypeErrorException(diagnostics.getDiagnostics().stream()
                        .filter(d -> d.getKind() == Diagnostic.Kind.ERROR)
                        .map(d -> AuroraDiagnostic.error(sourceMap.location(d.getPosition()),
                                readableMessage(d.getMessage(Locale.ROOT)), "Aurora JVM"))
                        .toList());
            }
            Files.createDirectories(outputDirectory);
            Path output = outputDirectory.resolve(className + ".class");
            try (var classes = Files.list(temporary)) {
                for (Path file : classes.filter(p -> p.getFileName().toString().endsWith(".class")).toList())
                    Files.copy(file, outputDirectory.resolve(file.getFileName()), StandardCopyOption.REPLACE_EXISTING);
            }
            return output;
        } finally {
            try (var paths = Files.walk(temporary)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(path);
            }
        }
    }

    private String generate(JvmModuleGraph graph, String className) {
        Program program = graph.units.getFirst().program;
        sourceMap.clear();
        temporaryId = 0;
        functions.clear();
        scopes.clear();
        scopes.push(new HashMap<>());
        functionOwners.clear();
        functionOwners.putAll(graph.owners);
        functions.putAll(graph.units.getFirst().visible);
        Set<String> names = new HashSet<>();
        for (Statement stmt : program.statements) {
            if (stmt instanceof Declaration d && !names.add(d.name))
                throw error(d, "Duplicate top-level declaration '" + d.name + "'");
            if (stmt instanceof FunctionDecl f) functions.put(f.name, f);
            else if (stmt instanceof Declaration && !(stmt instanceof FieldDecl))
                throw unsupported(stmt, "top-level declarations other than functions or variables");
        }
        StringBuilder result = new StringBuilder("public final class " + className + " {\n");
        for (JvmModuleGraph.Unit unit : graph.units) {
            if (unit.owner.isEmpty()) continue;
            functions.clear();
            functions.putAll(unit.visible);
            result.append("private static final class ").append(unit.owner).append(" {\n");
            for (FunctionDecl f : unit.own.values()) result.append(function(f));
            result.append("}\n");
        }
        functions.clear();
        functions.putAll(graph.units.getFirst().visible);
        for (Statement stmt : program.statements) {
            if (stmt instanceof FieldDecl f) {
                if (f.init == null) throw unsupported(f, "uninitialized top-level variables");
                String t = variableType(f);
                scopes.peek().put(f.name, t);
                result.append(sourceMap.mark(f, "private static " + (f.declType == FieldDecl.Type.VAL ? "final " : "")
                        + t + " " + name(f.name) + ";\n"));
            }
        }
        for (FunctionDecl f : graph.units.getFirst().own.values()) result.append(function(f));
        // A static initializer preserves script order and Java's final-field checks.
        result.append("static {\n");
        for (Statement stmt : program.statements) {
            if (stmt instanceof FieldDecl f)
                result.append(sourceMap.mark(f, name(f.name) + " = " + expression(f.init, scopes.peek().get(f.name)) + ";\n"));
            else if (!(stmt instanceof FunctionDecl)) result.append(statement(stmt));
        }
        result.append("}\npublic static void main(java.lang.String[] args) {}\n}\n");
        return sourceMap.mark(program, result.toString());
    }

    private String function(FunctionDecl f) {
        if (f.receiverType != null || !f.typeParams.isEmpty() || (f.modifiers != null && !f.modifiers.isEmpty()) || f.body == null)
            throw unsupported(f, "extension, generic, modified, or bodyless functions");
        scopes.push(new HashMap<>());
        String previousReturnType = currentReturnType;
        try {
            List<String> params = new ArrayList<>();
            for (ParamDecl p : f.params) {
                if (p.defaultValue != null || p.isVararg) throw unsupported(p, "default or vararg parameters");
                String t = type(p.type);
                scopes.peek().put(p.name, t);
                params.add(t + " " + name(p.name));
            }
            TypeNode returnType = f.returnType != null ? f.returnType : f.body.returnType;
            currentReturnType = type(returnType);
            return sourceMap.mark(f, "public static " + currentReturnType + " " + name(f.name) + "(" + String.join(",", params) + ")" + block(f.body));
        } finally { scopes.pop(); currentReturnType = previousReturnType; }
    }

    private String block(BlockStmt block) {
        scopes.push(new HashMap<>());
        try {
            StringBuilder out = new StringBuilder("{\n");
            for (Statement s : block.statements) out.append(statement(s));
            return out.append("}\n").toString();
        } finally { scopes.pop(); }
    }

    private String statement(Statement stmt) {
        return sourceMap.mark(stmt, emitStatement(stmt));
    }

    private String emitStatement(Statement stmt) {
        if (stmt instanceof BlockStmt b) return block(b);
        if (stmt instanceof FieldDecl f) {
            if (f._static || f.init == null) throw unsupported(f, "static or uninitialized local variables");
            String t = variableType(f);
            String init = expression(f.init, t);
            scopes.peek().put(f.name, t);
            return (f.declType == FieldDecl.Type.VAL ? "final " : "") + t + " " + name(f.name) + "=" + init + ";\n";
        }
        if (stmt instanceof ExprStmt e) {
            if (e.expr instanceof IfExpr i) return statement(new IfStmt(i.loc, i.condition, i.thenBlock, i.elseIfs, i.elseBlock));
            if (e.expr instanceof BinaryExpr b && isAssignment(b.op))
                return sourceMap.mark(b, assignment(b)) + ";\n";
            String value = expression(e.expr);
            if (e.expr instanceof CallExpr) return value + ";\n";
            throw unsupported(stmt, "discarded non-call expressions");
        }
        if (stmt instanceof ControlStmt.ReturnStmt r && r.value != null && currentReturnType.equals("void")
                && "void".equals(expressionType(r.value))) return expression(r.value) + "; return;\n";
        if (stmt instanceof ControlStmt.ReturnStmt r) return "return" + (r.value == null ? "" : " " + expression(r.value, currentReturnType)) + ";\n";
        if (stmt instanceof IfStmt i) {
            StringBuilder out = new StringBuilder("if (" + expression(i.condition) + ")" + block(i.thenBlock));
            for (IfStmt.ElseIf e : i.elseIfs) out.append("else if (").append(expression(e.condition)).append(")").append(block(e.block));
            if (i.elseBlock != null) out.append("else ").append(block(i.elseBlock));
            return out.toString();
        }
        if (stmt instanceof LoopStmt.WhileStmt w) return "while (" + expression(w.condition) + ")" + block(w.body);
        if (stmt instanceof LoopStmt.RepeatUntilStmt r)
            return "do " + block(r.body) + "while (!(" + expression(r.condition) + "));\n";
        if (stmt instanceof LoopStmt.ForStmt f) {
            if (f.iterable instanceof RangeExpr r) return rangeLoop(f, r);
            String iterableType = expressionType(f.iterable);
            if (iterableType == null || !iterableType.endsWith("[]")) throw unsupported(f, "iteration over non-array values");
            String iterable = expression(f.iterable);
            scopes.push(new HashMap<>());
            try {
                String elementType = iterableType.substring(0, iterableType.length() - 2);
                scopes.peek().put(f.varName, elementType);
                return "for (" + elementType + " " + name(f.varName) + " : " + iterable + ")" + block(f.body);
            } finally { scopes.pop(); }
        }
        if (stmt instanceof ControlStmt.BreakStmt b && b.label == null) return "break;\n";
        if (stmt instanceof ControlStmt.ContinueStmt c && c.label == null) return "continue;\n";
        throw unsupported(stmt, stmt.getClass().getSimpleName());
    }

    private String variableType(FieldDecl field) {
        String t = field.type == null ? expressionType(field.init) : type(field.type);
        if (t == null || t.equals("void")) throw unsupported(field, "variable type inference; add an explicit type");
        return t;
    }

    private String rangeLoop(LoopStmt.ForStmt loop, RangeExpr range) {
        if (!"int".equals(expressionType(range.start)) || !"int".equals(expressionType(range.end)))
            throw unsupported(range, "range bounds other than int");
        int id = temporaryId++;
        String cursor = "$range" + id, limit = "$limit" + id;
        String start = expression(range.start), end = expression(range.end);
        scopes.push(new HashMap<>());
        try {
            scopes.peek().put(loop.varName, "int");
            return "for (long " + cursor + " = " + start + ", " + limit + " = " + end + "; "
                    + cursor + (range.inclusive ? " <= " : " < ") + limit + "; " + cursor + "++) {\n"
                    + "final int " + name(loop.varName) + " = (int)" + cursor + ";\n" + block(loop.body) + "}\n";
        } finally { scopes.pop(); }
    }

    private String expression(Expr expr) {
        return expression(expr, null);
    }

    private String expression(Expr expr, String expectedType) {
        return sourceMap.mark(expr, emitExpression(expr, expectedType));
    }

    private String emitExpression(Expr expr, String expectedType) {
        if (expr instanceof LiteralExpr l) return switch (l.type) {
            case STRING -> quote((String) l.value);
            case NULL -> "null";
            case LONG -> l.value + "L";
            case FLOAT -> l.value + "f";
            default -> l.value.toString();
        };
        if (expr instanceof ArrayExpr a) {
            String arrayType = expectedType != null && expectedType.endsWith("[]") ? expectedType : expressionType(a);
            if (arrayType == null || !arrayType.endsWith("[]")) throw unsupported(a, "array element type inference; add an explicit array type");
            String elementType = arrayType.substring(0, arrayType.length() - 2);
            return "new " + arrayType + "{" + a.elements.stream().map(e -> expression(e, elementType)).collect(Collectors.joining(",")) + "}";
        }
        if (expr instanceof IndexExpr i) return "(" + expression(i.object) + ")[" + expression(i.index) + "]";
        if (expr instanceof AccessExpr a && a.object != null && !a.isSafe && !a.isStatic && a.member.equals("length")) {
            String ownerType = expressionType(a.object);
            if (ownerType != null && ownerType.endsWith("[]")) return "(" + expression(a.object) + ").length";
        }
        if (expr instanceof AccessExpr a && a.object == null) {
            if (expressionType(a) == null) throw error(a, "Unknown JVM variable '" + a.member + "'");
            return name(a.member);
        }
        if (expr instanceof CallExpr c && c.callee instanceof AccessExpr a) {
            if (a.object == null && scopes.stream().anyMatch(scope -> scope.containsKey(a.member)))
                throw error(c, "'" + a.member + "' is a variable; JVM function values are not yet supported");
            String callee;
            if (a.object == null && functions.containsKey(a.member)) {
                String owner = functionOwners.get(functions.get(a.member));
                callee = (owner.isEmpty() ? "" : owner + ".") + name(a.member);
            }
            else if (a.isStatic && !a.isSafe && a.object instanceof AccessExpr owner && owner.object == null
                    && owner.member.equals("Io") && (a.member.equals("print") || a.member.equals("println")))
                callee = "java.lang.System.out." + a.member;
            else throw unsupported(c, "this call target");
            List<String> args = new ArrayList<>();
            FunctionDecl target = a.object == null ? functions.get(a.member) : null;
            for (int index = 0; index < c.arguments.size(); index++) {
                CallExpr.Argument arg = c.arguments.get(index);
                if (arg.name != null || arg.isSpread) throw unsupported(c, "named or spread arguments");
                String parameterType = target != null && index < target.params.size() ? type(target.params.get(index).type) : null;
                args.add(expression(arg.value, parameterType));
            }
            return callee + "(" + String.join(",", args) + ")";
        }
        if (expr instanceof IfExpr i) {
            if (i.elseBlock == null) throw unsupported(i, "value-producing if without else");
            String result = branchValue(i.elseBlock, expectedType);
            for (int index = i.elseIfs.size() - 1; index >= 0; index--) {
                IfStmt.ElseIf branch = i.elseIfs.get(index);
                result = "(" + expression(branch.condition) + " ? " + branchValue(branch.block, expectedType) + " : " + result + ")";
            }
            return "(" + expression(i.condition) + " ? " + branchValue(i.thenBlock, expectedType) + " : " + result + ")";
        }
        if (expr instanceof UnaryExpr u && u.op != UnaryOperator.NONNULL) return "(" + u.op + expression(u.operand) + ")";
        if (expr instanceof BinaryExpr b) {
            if (b.op == BinaryOperator.IN || b.op == BinaryOperator.RANGE_EXCL || b.op == BinaryOperator.RANGE_INCL || b.op == BinaryOperator.ELVIS)
                throw unsupported(b, "operator " + b.op);
            if (isAssignment(b.op)) return "(" + assignment(b) + ")";
            String left = expression(b.left), right = expression(b.right);
            if ((b.op == BinaryOperator.EQ || b.op == BinaryOperator.NEQ)
                    && ("java.lang.String".equals(expressionType(b.left)) || "java.lang.String".equals(expressionType(b.right))))
                return (b.op == BinaryOperator.NEQ ? "!" : "") + "java.util.Objects.equals(" + left + "," + right + ")";
            String code = left + " " + b.op + " " + right;
            return "(" + code + ")";
        }
        throw unsupported(expr, expr.getClass().getSimpleName());
    }

    private String assignment(BinaryExpr expression) {
        return expression(expression.left) + " " + expression.op + " "
                + expression(expression.right, expressionType(expression.left));
    }

    private String expressionType(Expr e) {
        if (e instanceof ArrayExpr a) {
            String elementType = null;
            for (Expr element : a.elements) {
                String next = expressionType(element);
                if (next == null) return null;
                elementType = elementType == null ? next : commonType(elementType, next);
                if (elementType == null) return null;
            }
            return elementType == null ? null : elementType + "[]";
        }
        if (e instanceof IndexExpr i) {
            String ownerType = expressionType(i.object);
            return ownerType != null && ownerType.endsWith("[]") ? ownerType.substring(0, ownerType.length() - 2) : null;
        }
        if (e instanceof AccessExpr a && a.object != null && a.member.equals("length")) {
            String ownerType = expressionType(a.object);
            if (ownerType != null && ownerType.endsWith("[]")) return "int";
        }
        if (e instanceof LiteralExpr l) return switch (l.type) {
            case STRING -> "java.lang.String"; case BOOL -> "boolean"; case NULL -> null;
            default -> l.type.name().toLowerCase(Locale.ROOT);
        };
        if (e instanceof AccessExpr a && a.object == null) {
            for (Map<String, String> scope : scopes) if (scope.containsKey(a.member)) return scope.get(a.member);
        }
        if (e instanceof CallExpr c && c.callee instanceof AccessExpr a && a.object == null && functions.containsKey(a.member)) {
            FunctionDecl f = functions.get(a.member);
            return type(f.returnType != null ? f.returnType : f.body.returnType);
        }
        if (e instanceof IfExpr i) {
            String result = branchType(i.thenBlock);
            for (IfStmt.ElseIf branch : i.elseIfs) result = commonType(result, branchType(branch.block));
            if (i.elseBlock != null) result = commonType(result, branchType(i.elseBlock));
            return result;
        }
        if (e instanceof CallExpr c && c.callee instanceof AccessExpr a && a.isStatic
                && a.object instanceof AccessExpr owner && owner.object == null && owner.member.equals("Io")
                && (a.member.equals("print") || a.member.equals("println"))) return "void";
        if (e instanceof UnaryExpr u) return u.op == UnaryOperator.NOT ? "boolean" : expressionType(u.operand);
        if (e instanceof BinaryExpr b) {
            return switch (b.op) {
                case EQ, NEQ, LT, LE, GT, GE, AND, OR -> "boolean";
                default -> {
                    String l = expressionType(b.left), r = expressionType(b.right);
                    if ("java.lang.String".equals(l) || "java.lang.String".equals(r)) yield "java.lang.String";
                    if (l == null || r == null) yield null;
                    yield List.of("double", "float", "long", "int").stream().filter(t -> t.equals(l) || t.equals(r)).findFirst().orElse(null);
                }
            };
        }
        return null;
    }

    private String branchType(BlockStmt block) {
        if (block.statements.isEmpty()) return null;
        Statement last = block.statements.getLast();
        if (last instanceof ControlStmt.ReturnStmt r && r.value != null) return expressionType(r.value);
        if (last instanceof ExprStmt e) return expressionType(e.expr);
        return null;
    }

    private static String commonType(String left, String right) {
        if (left == null) return right;
        if (right == null || left.equals(right)) return left;
        List<String> numeric = List.of("double", "float", "long", "int");
        if (numeric.contains(left) && numeric.contains(right))
            return numeric.stream().filter(t -> t.equals(left) || t.equals(right)).findFirst().orElseThrow();
        return null;
    }

    private String branchValue(BlockStmt block, String expectedType) {
        if (block.statements.size() != 1) throw unsupported(block, "if value branches containing multiple statements");
        Statement statement = block.statements.getFirst();
        if (statement instanceof ControlStmt.ReturnStmt r && r.value != null) return expression(r.value, expectedType);
        if (statement instanceof ExprStmt e) return expression(e.expr, expectedType);
        throw unsupported(block, "if branch without a value");
    }

    private static String readableMessage(String message) {
        var matcher = java.util.regex.Pattern.compile("\\$a(?:[0-9a-f]+_)+").matcher(message);
        return matcher.replaceAll(match -> {
            StringBuilder identifier = new StringBuilder();
            for (String codePoint : match.group().substring(2).split("_"))
                identifier.appendCodePoint(Integer.parseInt(codePoint, 16));
            return java.util.regex.Matcher.quoteReplacement(identifier.toString());
        });
    }

    private static boolean isAssignment(BinaryOperator op) {
        return switch (op) { case ASSIGN, PLUS_ASSIGN, MINUS_ASSIGN, STAR_ASSIGN, SLASH_ASSIGN, PERCENT_ASSIGN -> true; default -> false; };
    }

    private static String type(TypeNode t) {
        if (t == null) return "void";
        if (!t.typeArguments.isEmpty() || t.suffixes.stream().anyMatch(s -> !(s instanceof TypeNode.TypeSuffix.Array)))
            throw unsupported(t, "generic, sized-array, or nullable types");
        String base = switch (t.name) {
            case "int", "long", "float", "double", "void" -> t.name;
            case "none" -> "void";
            case "bool" -> "boolean";
            case "string" -> "java.lang.String";
            default -> throw unsupported(t, "type " + t.name);
        };
        if (base.equals("void") && !t.suffixes.isEmpty()) throw unsupported(t, "void array elements");
        return base + "[]".repeat(t.suffixes.size());
    }

    private static String name(String identifier) {
        // Encode every identifier to avoid Java keywords and collisions with generated members.
        return "$a" + identifier.codePoints().mapToObj(c -> Integer.toHexString(c) + "_").collect(Collectors.joining());
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '\\' -> out.append("\\\\"); case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n"); case '\r' -> out.append("\\r"); case '\t' -> out.append("\\t");
                default -> { if (c < 32 || c == 127) out.append(String.format("\\%03o", (int)c)); else out.append(c); }
            }
        }
        return out.append('"').toString();
    }

    private static TypeErrorException unsupported(Node node, String feature) {
        return error(node, "JVM backend does not yet support " + feature);
    }
    private static TypeErrorException error(Node node, String message) {
        return new TypeErrorException(List.of(AuroraDiagnostic.error(node.loc, message, "Aurora JVM")));
    }

}
