package aurora.compiler.jvm;

import aurora.parser.SourceLocation;
import aurora.parser.tree.Node;

import java.util.*;
import java.util.regex.Pattern;

/** Tracks generated fragments back to AST nodes without exposing Java source coordinates. */
final class JvmSourceMap {
    // Literals escape control characters, so source text cannot impersonate these markers.
    private static final Pattern MARKER = Pattern.compile("\u0001(start|end):(\\d+)\u0002");
    private final List<Span> spans = new ArrayList<>();

    private static final class Span {
        final SourceLocation location;
        int start;
        int end;
        Span(SourceLocation location) { this.location = location; }
    }

    void clear() { spans.clear(); }

    String mark(Node node, String java) {
        int id = spans.size();
        spans.add(new Span(node.loc));
        return "\u0001start:" + id + "\u0002" + java + "\u0001end:" + id + "\u0002";
    }

    String prepare(String marked) {
        var matcher = MARKER.matcher(marked);
        StringBuilder java = new StringBuilder();
        int previous = 0;
        while (matcher.find()) {
            java.append(marked, previous, matcher.start());
            Span span = spans.get(Integer.parseInt(matcher.group(2)));
            if (matcher.group(1).equals("start")) span.start = java.length();
            else span.end = java.length();
            previous = matcher.end();
        }
        return java.append(marked, previous, marked.length()).toString();
    }

    SourceLocation location(long position) {
        return spans.stream().filter(s -> s.start <= position && position < s.end)
                .min(Comparator.comparingInt(s -> s.end - s.start))
                .map(s -> s.location).orElse(null);
    }
}
