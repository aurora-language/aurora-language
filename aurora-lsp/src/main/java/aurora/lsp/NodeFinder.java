package aurora.lsp;

/** Compatibility alias; AST traversal is shared with the compiler analyzer. */
public class NodeFinder extends aurora.analyzer.NodeFinder {
    public NodeFinder(int line, int column) {
        super(line, column);
    }
}
