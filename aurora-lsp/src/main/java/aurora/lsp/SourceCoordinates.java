package aurora.lsp;

import aurora.parser.SourceLocation;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.Range;

/** ANTLR uses Unicode code points; LSP's default position encoding is UTF-16. */
final class SourceCoordinates {
    private SourceCoordinates() {}

    static int toCodePoint(String source, int oneBasedLine, int utf16Column) {
        String line = line(source, oneBasedLine);
        if (line == null) return Math.max(0, utf16Column);
        int column = Math.min(Math.max(0, utf16Column), line.length());
        return line.codePointCount(0, column);
    }

    static int toUtf16(String source, int oneBasedLine, int codePointColumn) {
        String line = line(source, oneBasedLine);
        if (line == null) return Math.max(0, codePointColumn);
        int column = Math.min(Math.max(0, codePointColumn), line.codePointCount(0, line.length()));
        return line.offsetByCodePoints(0, column);
    }

    static Range range(SourceLocation loc, String source) {
        Position start = new Position(Math.max(0, loc.line() - 1), toUtf16(source, loc.line(), loc.column()));
        Position end = new Position(Math.max(start.getLine(), loc.endLine() - 1), toUtf16(source, loc.endLine(), loc.endColumn()));
        if (end.getLine() == start.getLine() && end.getCharacter() < start.getCharacter()) end.setCharacter(start.getCharacter());
        return new Range(start, end);
    }

    private static String line(String source, int oneBasedLine) {
        if (source == null || oneBasedLine < 1) return null;
        String[] lines = source.split("\\r?\\n", -1);
        return oneBasedLine > lines.length ? null : lines[oneBasedLine - 1];
    }
}
