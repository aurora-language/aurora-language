package aurora.analyzer;

import aurora.parser.SourceLocation;
import aurora.parser.tree.*;
import aurora.parser.tree.decls.*;
import aurora.parser.tree.expr.*;
import aurora.parser.tree.stmt.*;
import aurora.parser.tree.util.BinaryOperator;
import aurora.parser.tree.expr.LiteralExpr.LiteralType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static aurora.analyzer.TypeInferenceEngine.numericRank;

/**
 * A static analysis pass that evaluates type safety, focusing on nullability and basic inheritance.
 * This class implements a {@link NodeVisitor} that traverses the AST and collects type information,
 * reporting errors as {@link AuroraDiagnostic} objects for use in the CLI or LSP.
 */
public class TypeChecker implements NodeVisitor<TypeNode> {
    /** A list of diagnostics (errors and warnings) found during analysis. */
    private final List<AuroraDiagnostic> diagnostics = new ArrayList<>();

    /** A stack of symbol tables representing nested scopes. */
    private final List<Map<String, TypeNode>> scopes = new ArrayList<>();

    /** A map of global names to their declarations. */
    private final Map<String, Declaration> globals = new HashMap<>();

    /**
     * A flat cache of every type declaration found across all loaded modules.
     * Populated lazily on first access via {@link #getAllTypes()} and then reused.
     * Allows {@link #inherits} to follow parent-type references across module boundaries
     * without knowing which specific module owns each type.
     */
    private Map<String, Declaration> allTypeCache = null;

    /** The module resolver used to lookup types in other files. */
    private final ModuleResolver modules;

    /** The program AST root currently being checked. */
    private final Program currentProgram;

    /** Built-in "Any" type sentinel. */
    private final TypeNode ANY;

    /** Built-in "none" (null) type sentinel. */
    private final TypeNode NONE;

    private ClassDecl currentClass = null;

    /**
     * Guard set used to prevent infinite recursion when resolving type inheritance
     * chains that may be circular (e.g., through transitively imported modules).
     */
    private final Set<String> inheritanceGuard = new HashSet<>();

    /**
     * Initializes a new TypeChecker for the specified program.
     *
     * @param currentProgram The AST root to analyze.
     * @param modules        The resolver for module-level lookups.
     */
    public TypeChecker(Program currentProgram, ModuleResolver modules) {
        this.currentProgram = currentProgram;
        this.modules = modules;
        this.ANY  = new TypeNode(new SourceLocation(), "Any");
        this.NONE = new TypeNode(new SourceLocation(), "none");

        if (modules != null) {
            globals.putAll(modules.loadImplicitImports());
        }
    }

    // =========================================================================
    // Cross-module type resolution
    // =========================================================================

    /**
     * Builds and returns a flat map of every declaration found across all modules
     * that the {@link ModuleResolver} has already loaded into its cache.
     * The map is computed once and then reused for subsequent lookups.
     *
     * @return A map from simple type name to its declaration.
     */
    private Map<String, Declaration> getAllTypes() {
        if (allTypeCache != null) return allTypeCache;
        allTypeCache = new HashMap<>();

        // Seed with the current program's top-level declarations.
        if (currentProgram != null && currentProgram.statements != null) {
            for (aurora.parser.tree.Statement s : currentProgram.statements) {
                if (s instanceof Declaration d && d.name != null) {
                    allTypeCache.put(d.name, d);
                }
            }
        }

        // Add declarations from implicit imports (Aurora.Io, etc.).
        if (modules != null) {
            Map<String, Declaration> implicit = modules.loadImplicitImports();
            for (Map.Entry<String, Declaration> e : implicit.entrySet()) {
                allTypeCache.putIfAbsent(e.getKey(), e.getValue());
                // Also register under the simple (unqualified) name.
                String key = e.getKey();
                int dot = key.lastIndexOf('.');
                if (dot >= 0) allTypeCache.putIfAbsent(key.substring(dot + 1), e.getValue());
            }
        }

        // Harvest declarations from all modules that were explicitly imported.
        if (modules != null && currentProgram != null && currentProgram.imports != null) {
            for (Program.Import imp : currentProgram.imports) {
                Program mod = modules.loadModule(imp.path);
                harvestDeclarations(mod, new HashSet<>());
            }
        }

        // Harvest from Aurora/Runtime modules loaded implicitly.
        if (modules != null) {
            for (String path : aurora.Lib.implicitImports) {
                Program mod = modules.loadModule(path);
                harvestDeclarations(mod, new HashSet<>());
            }
        }

        return allTypeCache;
    }

    /**
     * Recursively adds every top-level declaration from {@code mod} into
     * {@link #allTypeCache}, following transitive imports.
     *
     * @param mod     The parsed program whose declarations should be harvested.
     * @param visited Paths already visited during this recursion to prevent cycles.
     */
    private void harvestDeclarations(Program mod, Set<String> visited) {
        if (mod == null || mod.statements == null) return;
        for (aurora.parser.tree.Statement s : mod.statements) {
            if (s instanceof Declaration d && d.name != null) {
                allTypeCache.putIfAbsent(d.name, d);
            }
        }
        if (mod.imports != null && modules != null) {
            for (Program.Import imp : mod.imports) {
                if (visited.add(imp.path)) {
                    Program sub = modules.loadModule(imp.path);
                    harvestDeclarations(sub, visited);
                }
            }
        }
    }

    /**
     * Resolves a type declaration by name, searching across all known modules.
     * This cross-module resolution is the key fix for inheritance chains that span
     * multiple files (e.g., {@code RuntimeError → Error → Throwable}).
     *
     * @param typeName The unqualified type name to resolve.
     * @return The matching {@link Declaration}, or {@code null} if not found.
     */
    private Declaration resolveTypeDeclaration(String typeName) {
        if (typeName == null || typeName.equals("Any") || typeName.equals("object")
                || typeName.equals("none") || typeName.equals("void")) {
            return null;
        }
        return getAllTypes().get(typeName);
    }

    // =========================================================================
    // Public API
    // =========================================================================

    /** @return The list of diagnostics collected during analysis. */
    public List<AuroraDiagnostic> getDiagnostics() { return diagnostics; }

    public void reportError(Node node, String message) {
        diagnostics.add(AuroraDiagnostic.error(node.loc, message, "Aurora TypeChecker"));
    }

    public void reportWarn(Node node, String message) {
        diagnostics.add(AuroraDiagnostic.warning(node.loc, message, "Aurora TypeChecker"));
    }

    public Map<String, Declaration> getGlobals() { return globals; }

    // =========================================================================
    // Scope management
    // =========================================================================

    private void beginScope() { scopes.add(new HashMap<>()); }

    private void endScope() { if (!scopes.isEmpty()) scopes.removeLast(); }

    private void declareVariable(String name, TypeNode type) {
        if (!scopes.isEmpty()) scopes.getLast().put(name, type != null ? type : ANY);
    }

    private TypeNode resolveVariable(String name) {
        for (int i = scopes.size() - 1; i >= 0; i--) {
            TypeNode t = scopes.get(i).get(name);
            if (t != null) return t;
        }
        return ANY;
    }

    // =========================================================================
    // Member resolution
    // =========================================================================

    /**
     * Looks up a member by name within a named type, including inherited members.
     *
     * @param typeName   The name of the type to search in.
     * @param memberName The name of the member to find.
     * @return The member's declaration, or {@code null} if not found.
     */
    private Declaration resolveMember(String typeName, String memberName) {
        return resolveMemberInNode(resolveTypeDeclaration(typeName), memberName);
    }

    /**
     * Recursively searches for a member in a type declaration node,
     * walking the superclass and interface chain.
     *
     * @param typeDecl   The declaration node representing the type.
     * @param memberName The name of the member to look for.
     * @return The member's declaration, or {@code null} if not found.
     */
    private Declaration resolveMemberInNode(Node typeDecl, String memberName) {
        switch (typeDecl) {
            case ClassDecl cls -> {
                if (cls.members != null) {
                    for (Declaration m : cls.members) {
                        if (memberName.equals(m.name)) return m;
                    }
                }
                if (cls.superClass != null) {
                    Declaration found = resolveMember(cls.superClass.name, memberName);
                    if (found != null) return found;
                }
                if (cls.interfaces != null) {
                    for (TypeNode iface : cls.interfaces) {
                        Declaration found = resolveMember(iface.name, memberName);
                        if (found != null) return found;
                    }
                }
            }
            case RecordDecl rec -> {
                if (rec.members != null) {
                    for (Declaration m : rec.members) {
                        if (memberName.equals(m.name)) return m;
                    }
                }
            }
            case InterfaceDecl iface -> {
                if (iface.members != null) {
                    for (Declaration m : iface.members) {
                        if (memberName.equals(m.name)) return m;
                    }
                }
                if (iface.interfaces != null) {
                    for (TypeNode parent : iface.interfaces) {
                        Declaration found = resolveMember(parent.name, memberName);
                        if (found != null) return found;
                    }
                }
            }
            case null, default -> {}
        }
        return null;
    }

    private TypeNode typeOfMember(Declaration member) {
        if (member instanceof FieldDecl field)   return field.type != null ? field.type : ANY;
        if (member instanceof FunctionDecl func) return func.returnType != null ? func.returnType : ANY;
        if (member instanceof MethodSignature s) return s.returnType != null ? s.returnType : ANY;
        return ANY;
    }

    // =========================================================================
    // Type compatibility
    // =========================================================================

    private boolean isAssignable(TypeNode target, TypeNode value) {
        if (target == null || value == null) return true;
        if (target.name.equals("Any") || value.name.equals("Any")) return true;
        if (value.name.equals("none")) {
            boolean nullable = target.suffixes.stream()
                    .anyMatch(s -> s instanceof TypeNode.TypeSuffix.Nullable);
            return nullable || target.name.equals("none");
        }
        if (target.name.equals(value.name) || target.name.equals("object")) return true;
        int tr = numericRank(target.name), vr = numericRank(value.name);
        if (tr >= 0 && vr >= 0) return vr <= tr;
        return inherits(resolveTypeDeclaration(value.name), target.name);
    }

    private boolean isCastable(TypeNode left, TypeNode right) {
        if (left == null || right == null) return true;
        if (left.name.equals("Any") || right.name.equals("Any")) return true;
        if (isAssignable(right, left) || isAssignable(left, right)) return true;
        if (numericRank(left.name) >= 0 && numericRank(right.name) >= 0) return true;
        Declaration ld = resolveTypeDeclaration(left.name);
        Declaration rd = resolveTypeDeclaration(right.name);
        return ld instanceof InterfaceDecl || rd instanceof InterfaceDecl;
    }

    /**
     * Recursively checks whether a declaration inherits from or implements
     * {@code targetName}, following the full class/interface hierarchy across
     * module boundaries.
     *
     * <p>{@link #inheritanceGuard} prevents infinite recursion for cyclic hierarchies.
     *
     * @param decl       The declaration to check.
     * @param targetName The name of the potential ancestor type.
     * @return {@code true} if the declaration is or inherits from {@code targetName}.
     */
    private boolean inherits(Node decl, String targetName) {
        if (decl == null) return false;

        String declName = switch (decl) {
            case ClassDecl c     -> c.name;
            case RecordDecl r    -> r.name;
            case InterfaceDecl i -> i.name;
            default              -> null;
        };

        if (declName == null) return false;
        if (declName.equals(targetName)) return true;

        String guardKey = declName + ">" + targetName;
        if (inheritanceGuard.contains(guardKey)) return false;
        inheritanceGuard.add(guardKey);
        try {
            switch (decl) {
                case ClassDecl cls -> {
                    if (cls.superClass != null) {
                        Declaration sd = resolveTypeDeclaration(cls.superClass.name);
                        if (inherits(sd, targetName)) return true;
                    }
                    if (cls.interfaces != null) {
                        for (TypeNode iface : cls.interfaces) {
                            Declaration id = resolveTypeDeclaration(iface.name);
                            if (inherits(id, targetName)) return true;
                        }
                    }
                }
                case RecordDecl rec -> {
                    if (rec.implementsInterfaces != null) {
                        for (TypeNode iface : rec.implementsInterfaces) {
                            Declaration id = resolveTypeDeclaration(iface.name);
                            if (inherits(id, targetName)) return true;
                        }
                    }
                }
                case InterfaceDecl iface -> {
                    if (iface.interfaces != null) {
                        for (TypeNode parent : iface.interfaces) {
                            Declaration pd = resolveTypeDeclaration(parent.name);
                            if (inherits(pd, targetName)) return true;
                        }
                    }
                }
                default -> {}
            }
        } finally {
            inheritanceGuard.remove(guardKey);
        }
        return false;
    }

    // =========================================================================
    // NodeVisitor implementation — statements
    // =========================================================================

    @Override public TypeNode visitNode(Node node) { return ANY; }

    @Override
    public TypeNode visitProgram(Program program) {
        for (aurora.parser.tree.Statement stmt : program.statements) {
            if (stmt instanceof Declaration decl) globals.put(decl.name, decl);
        }
        for (aurora.parser.tree.Statement stmt : program.statements) {
            visitStatement(stmt);
        }
        return ANY;
    }

    @Override public TypeNode visitProgramPackage(Program.Package pkg)               { return ANY; }
    @Override public TypeNode visitProgramImport(Program.Import imp)                  { return ANY; }
    @Override public TypeNode visitProgramImportWildCard(Program.ImportWildCard imp)  { return ANY; }
    @Override public TypeNode visitProgramImportAlias(Program.ImportAlias imp)        { return ANY; }
    @Override public TypeNode visitProgramImportMulti(Program.ImportMulti imp)        { return ANY; }
    @Override public TypeNode visitTypeNode(TypeNode type)                            { return type; }
    @Override public TypeNode visitTypeNodeLambda(TypeNode.Lambda lambda)             { return lambda; }

    @Override
    public TypeNode visitStatement(aurora.parser.tree.Statement stmt) {
        if (stmt instanceof ExprStmt s)         return visitExprStmt(s);
        if (stmt instanceof BlockStmt s)        return visitBlockStmt(s);
        if (stmt instanceof IfStmt s)           return visitIfStmt(s);
        if (stmt instanceof FieldDecl s)        return visitFieldDecl(s);
        if (stmt instanceof FunctionDecl s)     return visitFunctionDecl(s);
        if (stmt instanceof ClassDecl s)        return visitClassDecl(s);
        if (stmt instanceof EnumDecl s)         return visitEnumDecl(s);
        if (stmt instanceof RecordDecl s)       return visitRecordDecl(s);
        if (stmt instanceof InterfaceDecl s)    return visitInterfaceDecl(s);
        if (stmt instanceof LoopStmt s)         return visitLoopStmt(s);
        if (stmt instanceof ControlStmt s)      return visitControlStmt(s);
        if (stmt instanceof TryStmt s)          return visitTryStmt(s);
        return ANY;
    }

    @Override
    public TypeNode visitBlockStmt(BlockStmt stmt) {
        beginScope();
        for (aurora.parser.tree.Statement s : stmt.statements) visitStatement(s);
        endScope();
        return ANY;
    }

    @Override
    public TypeNode visitExprStmt(ExprStmt stmt) {
        if (stmt.expr != null) visitExpr(stmt.expr);
        return ANY;
    }

    @Override
    public TypeNode visitIfStmt(IfStmt stmt) {
        visitExpr(stmt.condition);
        visitBlockStmt(stmt.thenBlock);
        if (stmt.elseIfs != null) for (IfStmt.ElseIf e : stmt.elseIfs) visitIfStmtElseIf(e);
        if (stmt.elseBlock != null) visitBlockStmt(stmt.elseBlock);
        return ANY;
    }

    @Override
    public TypeNode visitIfStmtElseIf(IfStmt.ElseIf elseif) {
        visitExpr(elseif.condition);
        visitBlockStmt(elseif.block);
        return ANY;
    }

    @Override
    public TypeNode visitLoopStmt(LoopStmt stmt) {
        if (stmt instanceof LoopStmt.WhileStmt s)       return visitWhileStmt(s);
        if (stmt instanceof LoopStmt.RepeatUntilStmt s) return visitRepeatUntilStmt(s);
        if (stmt instanceof LoopStmt.ForStmt s)         return visitForStmt(s);
        return ANY;
    }

    @Override
    public TypeNode visitWhileStmt(LoopStmt.WhileStmt stmt) {
        visitExpr(stmt.condition);
        visitBlockStmt(stmt.body);
        return ANY;
    }

    @Override
    public TypeNode visitRepeatUntilStmt(LoopStmt.RepeatUntilStmt stmt) {
        visitBlockStmt(stmt.body);
        visitExpr(stmt.condition);
        return ANY;
    }

    @Override
    public TypeNode visitForStmt(LoopStmt.ForStmt stmt) {
        beginScope();
        TypeNode elemType = inferIterableElementType(stmt.iterable);
        declareVariable(stmt.varName, elemType);
        visitExpr(stmt.iterable);
        visitBlockStmt(stmt.body);
        endScope();
        return ANY;
    }

    private TypeNode inferIterableElementType(Expr expr) {
        if (expr instanceof RangeExpr r) return new TypeNode(r.loc, "int");
        TypeNode t = visitExpr(expr);
        if (t == null || t.name.equals("Any")) return ANY;
        if (t.suffixes != null && !t.suffixes.isEmpty()) {
            List<TypeNode.TypeSuffix> rest = t.suffixes.subList(0, t.suffixes.size() - 1);
            return new TypeNode(t.loc, t.nameLoc, t.name, t.typeArguments, rest);
        }
        if (t.typeArguments != null && !t.typeArguments.isEmpty()) return t.typeArguments.getFirst();
        return ANY;
    }

    @Override
    public TypeNode visitTryStmt(TryStmt stmt) {
        visitBlockStmt(stmt.tryBlock);
        for (TryStmt.CatchClause c : stmt.catches) visitTryStmtCatch(c);
        if (stmt.finallyBlock != null) visitBlockStmt(stmt.finallyBlock);
        return ANY;
    }

    @Override
    public TypeNode visitTryStmtCatch(TryStmt.CatchClause catchClause) {
        beginScope();
        declareVariable(catchClause.var(), catchClause.type());
        visitBlockStmt(catchClause.block());
        endScope();
        return ANY;
    }

    @Override public TypeNode visitMatchStmt(MatchStmt stmt)                               { return ANY; }
    @Override public TypeNode visitMatchCase(MatchStmt.MatchCase c)                        { return ANY; }
    @Override public TypeNode visitMatchPattern(MatchStmt.Pattern p)                       { return ANY; }
    @Override public TypeNode visitLiteralPattern(MatchStmt.LiteralPattern p)              { return ANY; }
    @Override public TypeNode visitRangePattern(MatchStmt.RangePattern p)                  { return ANY; }
    @Override public TypeNode visitIsPattern(MatchStmt.IsPattern p)                        { return ANY; }
    @Override public TypeNode visitIdentifierPattern(MatchStmt.IdentifierPattern p)        { return ANY; }
    @Override public TypeNode visitDestructurePattern(MatchStmt.DestructurePattern p)      { return ANY; }
    @Override public TypeNode visitDefaultPattern(MatchStmt.DefaultPattern p)              { return ANY; }
    @Override public TypeNode visitLabeledStmt(LabeledStmt stmt)                           { return ANY; }
    @Override public TypeNode visitInitializerBlock(InitializerBlock stmt)                 { return ANY; }

    @Override
    public TypeNode visitControlStmt(ControlStmt stmt) {
        if (stmt instanceof ControlStmt.ReturnStmt r)   return visitReturnStmt(r);
        if (stmt instanceof ControlStmt.ThrowStmt t)    return visitThrowStmt(t);
        if (stmt instanceof ControlStmt.BreakStmt b)    return visitBreakStmt(b);
        if (stmt instanceof ControlStmt.ContinueStmt c) return visitContinueStmt(c);
        return ANY;
    }

    @Override
    public TypeNode visitReturnStmt(ControlStmt.ReturnStmt stmt) {
        if (stmt.value != null) visitExpr(stmt.value);
        return ANY;
    }

    @Override
    public TypeNode visitThrowStmt(ControlStmt.ThrowStmt stmt) {
        TypeNode t = visitExpr(stmt.value);
        if (t != null && !t.name.equals("Any") && !t.name.equals("none")) {
            Declaration decl = resolveTypeDeclaration(t.name);
            // Only report an error when the type is resolvable AND confirmed not to inherit
            // from Throwable. If the declaration cannot be found, we skip the check to
            // avoid false positives for types loaded from modules not yet in the cache.
            if (decl != null && !inherits(decl, "Throwable")) {
                reportError(stmt, "Thrown type '" + t.name + "' must inherit from Throwable");
            }
        }
        return ANY;
    }

    @Override public TypeNode visitBreakStmt(ControlStmt.BreakStmt stmt)       { return ANY; }
    @Override public TypeNode visitContinueStmt(ControlStmt.ContinueStmt stmt) { return ANY; }
    @Override public TypeNode visitDeclaration(Declaration decl)                { return ANY; }
    @Override public TypeNode visitErrorNode(ErrorNode err)                     { return ANY; }

    // =========================================================================
    // NodeVisitor implementation — declarations
    // =========================================================================

    @Override
    public TypeNode visitClassDecl(ClassDecl decl) {
        globals.put(decl.name, decl);
        ClassDecl prev = currentClass;
        currentClass = decl;
        beginScope();
        if (decl.members != null) {
            for (Declaration member : decl.members) {
                if (member instanceof FieldDecl f) {
                    declareVariable(f.name, f.type);
                    if (f.init != null) {
                        TypeNode it = visitExpr(f.init);
                        if (!isAssignable(f.type, it))
                            reportError(f, "Cannot assign type '" + it + "' to '" + f.type + "'");
                    }
                } else if (member instanceof FunctionDecl fn) {
                    visitFunctionDecl(fn);
                } else if (member instanceof ConstructorDecl cn) {
                    visitConstructorDecl(cn);
                }
            }
        }
        endScope();
        currentClass = prev;
        return NONE;
    }

    @Override
    public TypeNode visitFieldDecl(FieldDecl decl) {
        declareVariable(decl.name, decl.type);
        if (decl.init != null) {
            TypeNode it = visitExpr(decl.init);
            if (!isAssignable(decl.type, it))
                reportError(decl, "Cannot assign type '" + it + "' to '" + decl.type + "'");
        }
        return NONE;
    }

    @Override
    public TypeNode visitFunctionDecl(FunctionDecl decl) {
        beginScope();
        if (decl.params != null) for (ParamDecl p : decl.params) declareVariable(p.name, p.type);
        if (decl.body != null) visitBlockStmt(decl.body);
        endScope();
        return NONE;
    }

    @Override
    public TypeNode visitConstructorDecl(ConstructorDecl decl) {
        beginScope();
        if (decl.params != null) for (ParamDecl p : decl.params) declareVariable(p.name, p.type);
        visitBlockStmt(decl.body);
        endScope();
        return NONE;
    }

    @Override
    public TypeNode visitClassParamDecl(ClassParamDecl decl) {
        TypeNode pt = decl.type != null ? decl.type : ANY;
        if (decl.defaultValue != null) {
            TypeNode dt = visitExpr(decl.defaultValue);
            if (!pt.name.equals("Any") && !isAssignable(pt, dt))
                reportError(decl.defaultValue,
                        "Default value of type '" + dt + "' is not assignable to '" + pt + "'");
        }
        declareVariable(decl.name, pt);
        return pt;
    }

    @Override public TypeNode visitEnumDecl(EnumDecl decl)           { return ANY; }
    @Override public TypeNode visitEnumMember(EnumDecl.EnumMember m) { return ANY; }
    @Override public TypeNode visitThreadDecl(ThreadDecl decl)        { return ANY; }

    @Override
    public TypeNode visitRecordDecl(RecordDecl decl) {
        beginScope();
        if (decl.members != null) {
            for (Declaration member : decl.members) {
                if (member instanceof FieldDecl f) {
                    declareVariable(f.name, f.type != null ? f.type : ANY);
                    if (f.init != null) {
                        TypeNode it = visitExpr(f.init);
                        if (f.type != null && !isAssignable(f.type, it))
                            reportError(f, "Cannot assign type '" + it + "' to '" + f.type + "'");
                    }
                } else if (member instanceof FunctionDecl fn) {
                    visitFunctionDecl(fn);
                } else if (member instanceof MethodSignature sig) {
                    visitMethodSignature(sig);
                }
            }
        }
        endScope();
        return ANY;
    }

    @Override
    public TypeNode visitParamDecl(ParamDecl decl) {
        TypeNode pt = decl.type != null ? decl.type : ANY;
        if (decl.defaultValue != null) {
            TypeNode dt = visitExpr(decl.defaultValue);
            if (!pt.name.equals("Any") && !isAssignable(pt, dt))
                reportError(decl.defaultValue,
                        "Default value of type '" + dt + "' is not assignable to '" + pt + "'");
        }
        declareVariable(decl.name, pt);
        return pt;
    }

    @Override
    public TypeNode visitMethodSignature(MethodSignature sig) {
        beginScope();
        if (sig.params != null)
            for (ParamDecl p : sig.params) declareVariable(p.name, p.type != null ? p.type : ANY);
        endScope();
        return sig.returnType != null ? sig.returnType : ANY;
    }

    @Override
    public TypeNode visitInterfaceDecl(InterfaceDecl decl) {
        globals.put(decl.name, decl);
        beginScope();
        if (decl.members != null) {
            for (Declaration m : decl.members) {
                if (m instanceof MethodSignature sig) visitMethodSignature(sig);
                else if (m instanceof FunctionDecl fn) visitFunctionDecl(fn);
            }
        }
        endScope();
        return ANY;
    }

    // =========================================================================
    // NodeVisitor implementation — expressions
    // =========================================================================

    @Override
    public TypeNode visitExpr(Expr expr) {
        return switch (expr) {
            case null             -> ANY;
            case LiteralExpr e   -> visitLiteralExpr(e);
            case BinaryExpr e    -> visitBinaryExpr(e);
            case UnaryExpr e     -> visitUnaryExpr(e);
            case CallExpr e      -> visitCallExpr(e);
            case AccessExpr e    -> visitAccessExpr(e);
            case IndexExpr e     -> visitIndexExpr(e);
            case CastExpr e      -> visitCastExpr(e);
            case TypeCheckExpr e -> visitTypeCheckExpr(e);
            case RangeExpr e     -> visitRangeExpr(e);
            case IfExpr e        -> visitIfExpr(e);
            case ElvisExpr e     -> visitElvisExpr(e);
            case LambdaExpr e    -> visitLambdaExpr(e);
            case MatchExpr e     -> visitMatchExpr(e);
            case SelfExpr e      -> visitSelfExpr(e);
            case SuperExpr e     -> visitSuperExpr(e);
            case AwaitExpr e     -> visitAwaitExpr(e);
            case ArrayExpr e     -> visitArrayExpr(e);
            case ThreadExpr e    -> visitThreadExpr(e);
            default              -> ANY;
        };
    }

    @Override
    public TypeNode visitLiteralExpr(LiteralExpr expr) {
        return switch (expr.type) {
            case LiteralType.INT    -> new TypeNode(expr.loc, "int");
            case LiteralType.STRING -> new TypeNode(expr.loc, "string");
            case LiteralType.NULL   -> NONE;
            case LiteralType.BOOL   -> new TypeNode(expr.loc, "bool");
            case LiteralType.FLOAT  -> new TypeNode(expr.loc, "float");
            case LiteralType.DOUBLE -> new TypeNode(expr.loc, "double");
            case LiteralType.LONG   -> new TypeNode(expr.loc, "long");
        };
    }

    @Override
    public TypeNode visitBinaryExpr(BinaryExpr expr) {
        TypeNode left  = visitExpr(expr.left);
        TypeNode right = visitExpr(expr.right);
        if (switch (expr.op) {
            case IN, EQ, NEQ, LT, LE, GT, GE, AND, OR -> true;
            default -> false;
        }) return new TypeNode(expr.loc, "bool");
        if (expr.op == BinaryOperator.ASSIGN) {
            if (!isAssignable(left, right))
                reportError(expr, "Cannot assign type '" + right + "' to '" + left + "'");
            return right;
        }
        return left;
    }

    @Override
    public TypeNode visitCallExpr(CallExpr expr) {
        List<TypeNode> argTypes = new ArrayList<>();
        for (CallExpr.Argument arg : expr.arguments) argTypes.add(visitExpr(arg.value));

        if (expr.callee instanceof SuperExpr) {
            if (currentClass != null && currentClass.superClass != null)
                return new TypeNode(expr.loc, currentClass.superClass.name);
            return ANY;
        }
        if (expr.callee instanceof SelfExpr)
            return currentClass != null ? new TypeNode(expr.loc, currentClass.name) : ANY;

        // receiver.method(…) or receiver::method(…).
        if (expr.callee instanceof AccessExpr access && access.object != null) {
            TypeNode rt = visitExpr(access.object);
            if (!rt.name.equals("Any")) {
                Declaration member = resolveMember(rt.name, access.member);
                if (member instanceof FunctionDecl fn) {
                    checkArguments(expr, fn, argTypes);
                    return fn.returnType != null ? fn.returnType : ANY;
                }
                if (member instanceof MethodSignature sig)
                    return sig.returnType != null ? sig.returnType : ANY;
            }
            return ANY;
        }

        // Bare name call: foo(…).
        if (expr.callee instanceof AccessExpr bare && bare.object == null) {
            Declaration d = globals.get(bare.member);
            if (d == null && currentClass != null && currentClass.members != null) {
                for (Declaration m : currentClass.members) {
                    if (bare.member.equals(m.name)) { d = m; break; }
                }
            }
            if (d == null && modules != null) d = modules.resolveFromImports(currentProgram, bare.member);
            if (d instanceof ClassDecl || d instanceof RecordDecl)
                return new TypeNode(expr.loc, bare.member);
            if (d instanceof FunctionDecl fn) {
                checkArguments(expr, fn, argTypes);
                return fn.returnType != null ? fn.returnType : ANY;
            }
        }
        return ANY;
    }

    /**
     * Validates argument count and types against a function's declared parameters.
     *
     * @param call     The call expression node (used for error location).
     * @param func     The resolved function declaration.
     * @param argTypes The inferred types of the actual arguments.
     */
    private void checkArguments(CallExpr call, FunctionDecl func, List<TypeNode> argTypes) {
        if (func.params == null) return;
        boolean hasVararg = func.params.stream().anyMatch(p -> p.isVararg);
        long required = func.params.stream().filter(p -> p.defaultValue == null && !p.isVararg).count();
        if (!hasVararg && (argTypes.size() < required || argTypes.size() > func.params.size()))
            reportError(call, "Expected " + func.params.size() + " arguments, but found " + argTypes.size());
        for (int i = 0; i < Math.min(func.params.size(), argTypes.size()); i++) {
            ParamDecl param = func.params.get(i);
            TypeNode argType = argTypes.get(i);
            if (param.type != null && !param.type.name.equals("Any")
                    && !isAssignable(param.type, argType))
                reportError(argType, "Argument " + (i + 1)
                        + ": expected '" + param.type + "', but found '" + argType + "'");
        }
    }

    @Override
    public TypeNode visitAccessExpr(AccessExpr expr) {
        if (expr.object == null) {
            TypeNode st = resolveVariable(expr.member);
            if (!st.name.equals("Any")) return st;
            Declaration d = globals.get(expr.member);
            if (d == null && modules != null)
                d = modules.resolveImportedModule(currentProgram, expr.member);
            if (d instanceof ClassDecl c)    return new TypeNode(expr.loc, c.name);
            if (d instanceof InterfaceDecl i) return new TypeNode(expr.loc, i.name);
            if (d instanceof FunctionDecl f) return f.returnType != null ? f.returnType : ANY;
            if (d instanceof FieldDecl f)    return f.type != null ? f.type : ANY;
            return st;
        }

        if (expr.object instanceof SelfExpr) {
            TypeNode st = resolveVariable(expr.member);
            if (!st.name.equals("Any")) return st;
            if (currentClass != null) {
                Declaration m = resolveMemberInNode(currentClass, expr.member);
                if (m != null) return typeOfMember(m);
            }
            return ANY;
        }

        TypeNode ot = visitExpr(expr.object);
        if (ot.name.equals("Any")) return ANY;
        Declaration member = resolveMember(ot.name, expr.member);
        return member != null ? typeOfMember(member) : ANY;
    }

    @Override public TypeNode visitUnaryExpr(UnaryExpr expr) {
        TypeNode operand = visitExpr(expr.operand);
        return expr.op == aurora.parser.tree.util.UnaryOperator.NOT ? new TypeNode(expr.loc, "bool") : operand;
    }
    @Override public TypeNode visitLambdaExpr(LambdaExpr expr) { return ANY; }

    @Override
    public TypeNode visitIndexExpr(IndexExpr expr) {
        TypeNode ot = visitExpr(expr.object);
        visitExpr(expr.index);
        if (ot.suffixes != null && !ot.suffixes.isEmpty()) {
            List<TypeNode.TypeSuffix> rest = ot.suffixes.subList(0, ot.suffixes.size() - 1);
            return new TypeNode(expr.loc, ot.nameLoc, ot.name, ot.typeArguments, rest);
        }
        return ANY;
    }

    @Override public TypeNode visitIfExpr(IfExpr expr)       { return ANY; }
    @Override public TypeNode visitElvisExpr(ElvisExpr expr) { return ANY; }

    @Override
    public TypeNode visitCastExpr(CastExpr expr) {
        TypeNode vt = visitExpr(expr.expr);
        if (!isCastable(vt, expr.type))
            reportError(expr, "inconvertible types: cannot cast '" + vt + "' to '" + expr.type + "'");
        return expr.type;
    }

    @Override public TypeNode visitMatchExpr(MatchExpr expr) { return ANY; }

    @Override
    public TypeNode visitRangeExpr(RangeExpr expr) { return new TypeNode(expr.loc, "Range"); }

    @Override
    public TypeNode visitTypeCheckExpr(TypeCheckExpr expr) {
        TypeNode left = visitExpr(expr.check);
        if (!isCastable(left, expr.type))
            reportError(expr, "inconvertible types: cannot check type between '" + left + "' and '" + expr.type + "'");
        return new TypeNode(expr.loc, "bool");
    }

    @Override public TypeNode visitThreadExpr(ThreadExpr expr) { return ANY; }

    @Override
    public TypeNode visitSelfExpr(SelfExpr expr) {
        return currentClass != null ? new TypeNode(expr.loc, currentClass.name) : ANY;
    }

    @Override public TypeNode visitSuperExpr(SuperExpr expr)        { return ANY; }
    @Override public TypeNode visitAwaitExpr(AwaitExpr expr)        { return ANY; }
    @Override public TypeNode visitArrayExpr(ArrayExpr expr)        { return ANY; }
    @Override public TypeNode visitUnaryExprGeneric(UnaryExpr expr) { return ANY; }

    // -------------------------------------------------------------------------
    // Overloaded helper accepting a TypeNode as location anchor for errors
    // -------------------------------------------------------------------------
    private void reportError(TypeNode anchor, String message) {
        diagnostics.add(AuroraDiagnostic.error(anchor.loc, message, "Aurora TypeChecker"));
    }
}