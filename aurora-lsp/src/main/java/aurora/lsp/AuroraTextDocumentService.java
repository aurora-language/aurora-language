package aurora.lsp;

import aurora.analyzer.AnalysisResult;
import aurora.analyzer.AuroraAnalyzer;
import aurora.analyzer.AuroraDiagnostic;
import aurora.analyzer.ModuleResolver;
import aurora.analyzer.NodeFinder;
import aurora.analyzer.SymbolResolver;
import aurora.parser.tree.Declaration;
import aurora.parser.tree.Node;
import aurora.parser.tree.Program;
import aurora.parser.tree.Program.Import;
import aurora.parser.tree.decls.*;
import org.eclipse.lsp4j.*;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.TextDocumentService;

import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Implementation of the {@link TextDocumentService} for Aurora.
 * Manages the lifecycle of text documents, performing on-the-fly parsing,
 * type checking, and providing IDE features like completion and hover.
 */
public class AuroraTextDocumentService implements TextDocumentService {
    /** The parent language server instance. */
    private final AuroraLanguageServer server;

    /** Sentinel value representing a verified lack of hover information for a position. */
    private static final Hover EMPTY_HOVER = new Hover(new MarkupContent(MarkupKind.MARKDOWN, ""));

    /** A map of document URIs to their parsed AST {@link Program} nodes. */
    private final Map<String, Program> astMap = new ConcurrentHashMap<>();

    /** Resolves modules and library paths for cross-file features. */
    private final ModuleResolver moduleResolver = new ModuleResolver();

    private final Map<String, String> sourceCache = new ConcurrentHashMap<>();

    /**
     * Constructs a new AuroraTextDocumentService.
     *
     * @param server The language server instance this service belongs to.
     */
    public AuroraTextDocumentService(AuroraLanguageServer server) {
        this.server = server;
    }

    void setWorkspaceRoot(String uri) {
        Path root = filePath(uri);
        if (root != null) moduleResolver.setProjectRoot(root);
    }

    private static Path filePath(String uri) {
        try {
            URI parsed = URI.create(uri);
            if (!"file".equalsIgnoreCase(parsed.getScheme())) return null;
            return Paths.get(parsed).toAbsolutePath().normalize();
        } catch (IllegalArgumentException e) { return null; }
    }

    private void updateModuleSource(String uri, String text) {
        Path file = filePath(uri);
        if (file != null) moduleResolver.updateSource(file, text);
    }

    private void revalidateDependents(String changedUri) {
        hoverCache.clear();
        sourceCache.forEach((uri, text) -> {
            if (!uri.equals(changedUri)) validateDocument(uri, text);
        });
    }

    void refreshWorkspace() {
        moduleResolver.invalidateAll();
        revalidateDependents(null);
    }

    private String sourceFor(String uri) {
        String source = sourceCache.get(uri);
        if (source != null) return source;
        Path file = filePath(uri);
        if (file != null) {
            try { return java.nio.file.Files.readString(file); }
            catch (java.io.IOException ignored) { }
        }
        return null;
    }

    private String definitionUri(Node node, String currentUri) {
        String sourceName = node.loc.sourceName();
        if (sourceName == null || sourceName.equals("<unknown>") || sourceName.equals(currentUri)) return currentUri;
        Path file = filePath(sourceName);
        if (file != null) return file.toUri().toString();
        try {
            Path path = Paths.get(sourceName);
            if (!path.isAbsolute() && moduleResolver.getProjectRoot() != null)
                path = moduleResolver.getProjectRoot().resolve(path);
            return path.isAbsolute() ? path.normalize().toUri().toString() : currentUri;
        } catch (IllegalArgumentException e) { return currentUri; }
    }

    /**
     * Cache: "uri:line:col" → computed Hover (null means already checked, no
     * hover). Use sentinel.
     */
    private final Map<String, Hover> hoverCache = new ConcurrentHashMap<>();

    @Override
    public void didOpen(DidOpenTextDocumentParams params) {
        String uri = params.getTextDocument().getUri();
        String text = params.getTextDocument().getText();
        LspLogger.log("didOpen: " + uri);
        initProjectRoot(uri);
        hoverCache.keySet().removeIf(k -> k.startsWith(uri + ":"));
        sourceCache.put(uri, text);
        updateModuleSource(uri, text);

        validateDocument(uri, text);
        revalidateDependents(uri);
    }

    /**
     * Attempts to identify the project root directory from a document URI.
     * Searches upwards for common project markers like {@code aurora/lib}, {@code pom.xml}, or {@code package.json}.
     *
     * @param uri The URI of the document to start the search from.
     */
    private void initProjectRoot(String uri) {
        if (moduleResolver.getProjectRoot() != null)
            return;
        try {
            Path docPath = Paths.get(new URI(uri.replace("%3A", ":")));
            Path candidate = docPath.getParent();
            while (candidate != null) {
                if (candidate.resolve("aurora/lib").toFile().isDirectory()
                        || candidate.resolve("pom.xml").toFile().exists()
                        || candidate.resolve("package.json").toFile().exists()) {
                    moduleResolver.setProjectRoot(candidate);
                    LspLogger.log("  projectRoot set to: " + candidate);
                    return;
                }
                candidate = candidate.getParent();
            }
        } catch (Exception e) {
            LspLogger.error("  initProjectRoot failed", e);
        }
    }

    @Override
    public void didChange(DidChangeTextDocumentParams params) {
        if (params.getContentChanges().isEmpty()) return;
        String text = params.getContentChanges().getLast().getText();
        String uri = params.getTextDocument().getUri();
        LspLogger.log("didChange: " + uri);
        hoverCache.keySet().removeIf(k -> k.startsWith(uri + ":"));
        sourceCache.put(uri, text);
        updateModuleSource(uri, text);
        validateDocument(uri, text);
        revalidateDependents(uri);
    }

    @Override
    public void didSave(DidSaveTextDocumentParams params) {
    }

    @Override
    public void didClose(DidCloseTextDocumentParams params) {
        String uri = params.getTextDocument().getUri();
        astMap.remove(uri);
        sourceCache.remove(uri);
        Path closedFile = filePath(uri);
        if (closedFile != null) moduleResolver.closeSource(closedFile);
        server.getClient().publishDiagnostics(new PublishDiagnosticsParams(uri, Collections.emptyList()));
        hoverCache.keySet().removeIf(k -> k.startsWith(uri + ":"));
        revalidateDependents(uri);
    }

    @Override
    public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(
            DefinitionParams params) {
        String uri = params.getTextDocument().getUri();
        Program program = astMap.get(uri);
        if (program == null)
            return CompletableFuture.completedFuture(Either.forLeft(Collections.emptyList()));

        int line = params.getPosition().getLine() + 1;
        int charPos = SourceCoordinates.toCodePoint(sourceCache.get(uri), line, params.getPosition().getCharacter());

        NodeFinder finder = new NodeFinder(line, charPos);
        List<Node> path = finder.findPath(program);
        Node node = (path != null && !path.isEmpty()) ? path.getLast() : null;

        Node decl = SymbolResolver.resolve(node, path, program, moduleResolver);

        if (decl != null && decl.loc != null) {
            String targetUri = definitionUri(decl, uri);
            Range range = SourceCoordinates.range(decl.loc, sourceFor(targetUri));
            Location location = new Location(targetUri, range);
            return CompletableFuture.completedFuture(Either.forLeft(Collections.singletonList(location)));
        }

        return CompletableFuture.completedFuture(Either.forLeft(Collections.emptyList()));
    }

    @Override
    public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(CompletionParams position) {
        String uri = position.getTextDocument().getUri();
        Program program = astMap.get(uri);
        List<CompletionItem> items = new ArrayList<>();

        // Add keywords
        var vocabulary = aurora.compiler.antlr.AuroraLexer.VOCABULARY;
        for (int token = 1; token <= vocabulary.getMaxTokenType(); token++) {
            String literal = vocabulary.getLiteralName(token);
            if (literal == null || !literal.matches("'[a-z]+'")) continue;
            String kw = literal.substring(1, literal.length() - 1);
            CompletionItem item = new CompletionItem(kw);
            item.setKind(CompletionItemKind.Keyword);
            items.add(item);
        }

        if (program != null) {
            if (program.statements != null) {
                for (aurora.parser.tree.Statement stmt : program.statements) {
                    if (stmt instanceof Declaration decl) {
                        addCompletionItem(items, decl);
                    }
                }
            }
            if (program.imports != null) {
                for (Program.Import imp : program.imports) {
                    Program importedProgram = moduleResolver.loadModule(imp.path);
                    if (importedProgram != null && importedProgram.statements != null) {
                        for (aurora.parser.tree.Statement stmt : importedProgram.statements) {
                            if (stmt instanceof Declaration decl) {
                                addCompletionItem(items, decl);
                            }
                        }
                    }
                }
            }
        }

        return CompletableFuture.completedFuture(Either.forLeft(items));
    }

    /**
     * Adds a completion item for a declaration to the provided list.
     * Sets the appropriate icon and detail string based on the declaration type.
     *
     * @param items The list of completion items to populate.
     * @param decl  The declaration to add.
     */
    private void addCompletionItem(List<CompletionItem> items, Declaration decl) {
        String name = decl.name;
        if (name == null || name.isEmpty() || name.equals("<anonymous>"))
            return;

        CompletionItem item = new CompletionItem(name);
        switch (decl) {
            case FunctionDecl functionDecl -> {
                item.setKind(CompletionItemKind.Function);
                item.setDetail("fun " + name);
            }
            case ClassDecl classDecl -> {
                item.setKind(CompletionItemKind.Class);
                item.setDetail("class " + name);
            }
            case InterfaceDecl interfaceDecl -> {
                item.setKind(CompletionItemKind.Interface);
                item.setDetail("trait " + name);
            }
            case RecordDecl recordDecl -> {
                item.setKind(CompletionItemKind.Struct);
                item.setDetail("record " + name);
            }
            case EnumDecl enumDecl -> {
                item.setKind(CompletionItemKind.Enum);
                item.setDetail("enum " + name);
            }
            case FieldDecl field -> {
                item.setKind(CompletionItemKind.Field);
                item.setDetail((field._static ? "static " : "") + field.declType.name().toLowerCase() + " " + name);
            }
            default -> item.setKind(CompletionItemKind.Variable);
        }
        items.add(item);
    }

    @Override
    public CompletableFuture<Hover> hover(HoverParams params) {
        String uri = params.getTextDocument().getUri();
        Program program = astMap.get(uri);

        int line = params.getPosition().getLine() + 1; // LSP 0-based → Aurora 1-based
        int charPos = SourceCoordinates.toCodePoint(sourceCache.get(uri), line, params.getPosition().getCharacter());

        // Fast path: return cached result
        String cacheKey = uri + ":" + line + ":" + charPos;
        if (hoverCache.containsKey(cacheKey)) {
            Hover cached = hoverCache.get(cacheKey);
            return CompletableFuture.completedFuture(cached == EMPTY_HOVER ? null : cached);
        }

        LspLogger.log("hover request: uri=%s line=%d char=%d  astMap.contains=%b",
                uri, line, charPos, program != null);

        if (program == null) {
            hoverCache.put(cacheKey, EMPTY_HOVER);
            return CompletableFuture.completedFuture(null);
        }

        NodeFinder finder = new NodeFinder(line, charPos);
        List<Node> path = finder.findPath(program);
        Node node = (path != null && !path.isEmpty()) ? path.getLast() : null;

        LspLogger.log("  NodeFinder result: pathSize=%d  node=%s",
                path != null ? path.size() : -1,
                node != null ? node.getClass().getSimpleName() + " @ " + node.loc : "null");

        Node decl = SymbolResolver.resolve(node, path, program, moduleResolver);

        LspLogger.log("  SymbolResolver result: %s",
                decl != null ? decl.getClass().getSimpleName() : "null");

        if (decl != null) {
            Hover hover = new Hover(new MarkupContent(MarkupKind.MARKDOWN, buildHoverContent(decl)));
            hoverCache.put(cacheKey, hover);
            return CompletableFuture.completedFuture(hover);
        }

        hoverCache.put(cacheKey, EMPTY_HOVER);
        return CompletableFuture.completedFuture(null);
    }

    /**
     * Builds the markdown content for a hover tooltip based on a declaration node.
     * Generates a "Aurora" code block with the declaration signature.
     *
     * @param decl The declaration to document.
     * @return A markdown string for the hover tooltip.
     */
    private String buildHoverContent(Node decl) {
        StringBuilder code = new StringBuilder();

        switch (decl) {
            case FunctionDecl func -> {
                if (func.visibility != null)
                    code.append(func.visibility).append(" ");
                if (func.modifiers != null)
                    func.modifiers.forEach(m -> code.append(m).append(" "));
                code.append("fun ").append(func.name).append("(");
                if (func.params != null) {
                    for (int i = 0; i < func.params.size(); i++) {
                        if (i > 0)
                            code.append(", ");
                        code.append(func.params.get(i).toString());
                    }
                }
                code.append(")");
                if (func.returnType != null)
                    code.append(": ").append(func.returnType);
            }
            case FieldDecl field -> {
                if (field.visibility != null)
                    code.append(field.visibility).append(" ");
                if (field._static)
                    code.append("static ");
                code.append(field.declType.name().toLowerCase()).append(" ").append(field.name);
                if (field.type != null && !field.type.name.equals("none"))
                    code.append(": ").append(field.type);
                else if (field.init != null)
                    code.append(" = ").append(field.init);
            }
            case ParamDecl param -> {
                code.append("(parameter) ").append(param.name);
                if (param.type != null)
                    code.append(": ").append(param.type);
            }
            case ClassDecl cls -> {
                if (cls.visibility != null)
                    code.append(cls.visibility).append(" ");
                if (cls.isAbstract)
                    code.append("abstract ");
                code.append("class ").append(cls.name);
                if (!cls.typeParams.isEmpty())
                    code.append("<").append(cls.typeParams.stream().map(Object::toString).collect(Collectors.joining(", "))).append(">");
                if (cls.superClass != null)
                    code.append(" : ").append(cls.superClass);
                if (cls.members != null) {
                    for (Declaration member : cls.members) {
                        if (member instanceof ConstructorDecl ctor) {
                            code.append("\n\nconstructor(");
                            if (ctor.params != null) {
                                for (int i = 0; i < ctor.params.size(); i++) {
                                    if (i > 0)
                                        code.append(", ");
                                    code.append(ctor.params.get(i).toString());
                                }
                            }
                            code.append(")");
                        }
                    }
                }
            }
            case RecordDecl rec -> {
                if (rec.visibility != null)
                    code.append(rec.visibility).append(" ");
                code.append("record ").append(rec.name);
            }
            case InterfaceDecl iface -> {
                if (iface.visibility != null)
                    code.append(iface.visibility).append(" ");
                code.append("trait ").append(iface.name);
            }
            case ConstructorDecl ctor -> {
                if (ctor.visibility != null)
                    code.append(ctor.visibility).append(" ");
                code.append("constructor(");
                if (ctor.params != null) {
                    for (int i = 0; i < ctor.params.size(); i++) {
                        if (i > 0)
                            code.append(", ");
                        code.append(ctor.params.get(i).toString());
                    }
                }
                code.append(")");
            }
            case Import imp -> {
                return "**import** `" + imp.path + "`";
            }
            default -> {
                String raw = decl.toString();
                if (raw.length() > 300)
                    raw = raw.substring(0, 300) + "\n// ...";
                code.append(raw);
            }
        }

        return "```aurora\n" + code + "\n```";
    }

    /**
     * Validates a document by parsing and type-checking it via {@link AuroraAnalyzer},
     * then publishes diagnostics to the client.
     */
    private void validateDocument(String uri, String text) {
        LspLogger.log("validateDocument: %s  textLen=%d", uri, text.length());

        AnalysisResult result = new AuroraAnalyzer().analyze(text, uri, moduleResolver);

        if (result.program() != null) {
            astMap.put(uri, result.program());
        } else {
            astMap.remove(uri);
        }

        LspLogger.log("  analysis done: %d diagnostics", result.diagnostics().size());

        List<Diagnostic> lspDiags = result.diagnostics().stream()
                .map(this::toLspDiagnostic)
                .collect(Collectors.toList());

        try {
            server.getClient().publishDiagnostics(new PublishDiagnosticsParams(uri, lspDiags));
        } catch (Exception e) {
            LspLogger.error("Failed to publish diagnostics for " + uri, e);
        }
    }

    /** Converts an {@link AuroraDiagnostic} to an LSP4J {@link Diagnostic}. */
    private Diagnostic toLspDiagnostic(AuroraDiagnostic d) {
        Diagnostic diag = new Diagnostic();
        diag.setSource(d.source());
        diag.setMessage(d.message());
        diag.setSeverity(switch (d.severity()) {
            case WARNING     -> DiagnosticSeverity.Warning;
            case INFORMATION -> DiagnosticSeverity.Information;
            case HINT        -> DiagnosticSeverity.Hint;
            default          -> DiagnosticSeverity.Error;
        });
        if (d.location() != null) {
            diag.setRange(SourceCoordinates.range(d.location(), sourceFor(d.location().sourceName())));
        } else {
            diag.setRange(new Range(new Position(0, 0), new Position(0, 1)));
        }
        return diag;
    }

    @Override
    public CompletableFuture<SemanticTokens> semanticTokensFull(SemanticTokensParams params) {
        String uri = params.getTextDocument().getUri();
        Program program = astMap.get(uri);
        String source = sourceCache.get(uri);
        LspLogger.log("semanticTokensFull request for %s (AST exists: %b)", uri, program != null);
        if (program == null) {
            return CompletableFuture.completedFuture(new SemanticTokens(Collections.emptyList()));
        }

        try {
            List<Integer> tokens = SemanticTokenVisitor.getTokens(program, moduleResolver, source);
            return CompletableFuture.completedFuture(new SemanticTokens(tokens));
        } catch (Exception e) {
            LspLogger.error("Failed to generate semantic tokens for " + uri, e);
            return CompletableFuture.completedFuture(new SemanticTokens(Collections.emptyList()));
        }
    }
}