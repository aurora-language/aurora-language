package aurora.compiler.jvm;

import aurora.analyzer.*;
import aurora.compiler.TypeErrorException;
import aurora.parser.tree.*;
import aurora.parser.tree.decls.FunctionDecl;
import aurora.parser.tree.util.Visibility;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.*;

/** Resolves function modules without merging their lexical namespaces. */
final class JvmModuleGraph {
    static final class Unit {
        final Program program;
        final String owner;
        final Map<String, FunctionDecl> own = new LinkedHashMap<>();
        final Map<String, FunctionDecl> visible = new LinkedHashMap<>();
        Unit(Program program, String owner) { this.program = program; this.owner = owner; }
    }

    final List<Unit> units = new ArrayList<>();
    final Map<FunctionDecl, String> owners = new IdentityHashMap<>();
    private final Map<Path, Unit> loaded = new HashMap<>();
    private final Set<Unit> active = Collections.newSetFromMap(new IdentityHashMap<>());
    private final ModuleResolver modules;

    JvmModuleGraph(Program program, ModuleResolver modules) throws IOException {
        this.modules = modules;
        Unit root = new Unit(program, "");
        try {
            String name = program.loc.sourceName();
            Path file = name.startsWith("file:") ? Path.of(URI.create(name)) : Path.of(name);
            loaded.put(file.toAbsolutePath().normalize(), root);
        } catch (IllegalArgumentException ignored) { }
        visit(root);
    }

    private void visit(Unit unit) throws IOException {
        active.add(unit);
        units.add(unit);
        for (Statement stmt : unit.program.statements) {
            if (stmt instanceof FunctionDecl f) {
                if (unit.own.putIfAbsent(f.name, f) != null) throw error(f, "Duplicate function '" + f.name + "'");
                owners.put(f, unit.owner);
            } else if (!unit.owner.isEmpty()) {
                throw error(stmt, "JVM imported modules currently support function declarations only");
            }
        }
        unit.visible.putAll(unit.own);
        for (Program.Import imp : unit.program.imports) {
            if (imp.getClass() != Program.Import.class) throw error(imp, "JVM import aliases and wildcard imports are not yet supported");
            if (imp.path.equals("Aurora.Io")) continue;
            ModuleResolver.ModuleSource source = modules.findSource(imp.path);
            if (source == null) throw error(imp, "Module not found: " + imp.path);
            Unit dependency = loaded.get(source.file());
            if (dependency != null && active.contains(dependency)) throw error(imp, "Cyclic JVM module import: " + imp.path);
            if (dependency == null) {
                AnalysisResult result = new AuroraAnalyzer().analyze(source.text(), source.file().toUri().toString(), modules);
                if (result.hasErrors()) throw new TypeErrorException(result.diagnostics());
                dependency = new Unit(result.program(), "$module" + units.size());
                loaded.put(source.file(), dependency);
                visit(dependency);
            }
            for (FunctionDecl exported : dependency.own.values()) {
                if (exported.visibility != Visibility.PUBLIC || unit.own.containsKey(exported.name)) continue;
                FunctionDecl previous = unit.visible.putIfAbsent(exported.name, exported);
                if (previous != null && previous != exported) throw error(imp, "Ambiguous imported function '" + exported.name + "'");
            }
        }
        active.remove(unit);
    }

    private static TypeErrorException error(Node node, String message) {
        return new TypeErrorException(List.of(AuroraDiagnostic.error(node.loc, message, "Aurora JVM")));
    }
}
