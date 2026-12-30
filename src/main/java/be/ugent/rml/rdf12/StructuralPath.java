package be.ugent.rml.rdf12;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.json.JsonReadFeature;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static be.ugent.rml.rdf12.NativeMapping.require;

/**
 * Structural JSONPath segments (RFC 9535 §2). Compile the complete expression, never a
 * recognized prefix. Selections keep source objects intact, including exact numbers.
 */
final class StructuralPath {
    private static final Pattern NAME = Pattern.compile("[a-zA-Z_\\x{80}-\\x{10ffff}][a-zA-Z_0-9\\x{80}-\\x{10ffff}]*");
    private static final Pattern INTEGER = Pattern.compile("0|-?[1-9][0-9]*");
    private static final JsonFactory STRINGS = JsonFactory.builder().enable(JsonReadFeature.ALLOW_SINGLE_QUOTES).build();
    private final List<Segment> segments;

    private interface Selector {
        void select(Object node, List<Object> output);
    }

    private static void add(List<Object> output, Object value) {
        if (value != null) output.add(value);
    }

    private static Iterable<?> children(Object node) {
        if (node instanceof Map<?, ?> fields) return fields.values();
        if (node instanceof List<?> list) return list;
        return List.of();
    }

    private static final Selector WILDCARD = (node, output) -> {
        for (Object child : children(node)) add(output, child);
    };

    private record Member(String name) implements Selector {
        public void select(Object node, List<Object> output) {
            if (node instanceof Map<?, ?> fields) add(output, fields.get(name));
        }
    }

    private record Index(long position) implements Selector {
        public void select(Object node, List<Object> output) {
            if (!(node instanceof List<?> list)) return;
            long index = position < 0 ? list.size() + position : position;
            if (index >= 0 && index < list.size()) add(output, list.get((int) index));
        }
    }

    private record Slice(Long start, Long end, long step) implements Selector {
        private long bound(Long value, int size, long fallback) {
            if (value == null) return fallback;
            long index = value < 0 ? size + value : value;
            return step > 0 ? Math.clamp(index, 0, size) : Math.clamp(index, -1, size - 1);
        }

        public void select(Object node, List<Object> output) {
            if (!(node instanceof List<?> list) || step == 0) return;
            int n = list.size();
            long first = bound(start, n, step > 0 ? 0 : n - 1);
            long stop = bound(end, n, step > 0 ? n : -1);
            for (long i = first; step > 0 ? i < stop : i > stop; i += step) add(output, list.get((int) i));
        }
    }

    private record Segment(boolean recursive, List<Selector> selectors) {
        void apply(Object node, List<Object> output) {
            for (Selector selector : selectors) selector.select(node, output);
            if (recursive) {
                for (Object child : children(node)) if (child != null) apply(child, output);
            }
        }
    }

    StructuralPath(String expression) {
        segments = new Parser(expression).parse();
    }

    List<Object> read(Object root) {
        if (root == null) return List.of();
        List<Object> matches = List.of(root);
        for (Segment segment : segments) {
            List<Object> next = new ArrayList<>();
            for (Object match : matches) segment.apply(match, next);
            matches = next;
        }
        return matches;
    }

    private static final class Parser {
        private final String input;
        private int offset;

        Parser(String input) {
            this.input = input;
        }

        List<Segment> parse() {
            require(take('$'), "Expected JSONPath root");
            List<Segment> result = new ArrayList<>();
            while (offset < input.length()) {
                spaces();
                boolean dot = take('.');
                boolean recursive = dot && take('.');
                List<Selector> choices = new ArrayList<>();
                if ((!dot || recursive) && take('[')) {
                    do {
                        spaces();
                        choices.add(choice());
                        spaces();
                    } while (take(','));
                    require(take(']'), "Expected end of JSONPath bracket");
                } else {
                    require(dot, "Expected JSONPath segment");
                    choices.add(take('*') ? WILDCARD : new Member(token(NAME)));
                }
                result.add(new Segment(recursive, choices));
            }
            return result;
        }

        private Selector choice() {
            if (take('*')) return WILDCARD;
            if (peek() == '\'' || peek() == '"') return new Member(quoted());
            Long start = number();
            if (!take(':')) {
                require(start != null, "Expected JSONPath selector");
                return new Index(start);
            }
            Long end = number();
            Long step = take(':') ? number() : null;
            return new Slice(start, end, step == null ? 1 : step);
        }

        private String quoted() {
            int start = offset;
            char quote = input.charAt(offset++);
            while (offset < input.length()) {
                if (take(quote)) {
                    try (var parser = STRINGS.createParser(input.substring(start, offset))) {
                        parser.nextToken();
                        String name = parser.getText();
                        require(NativeTerms.scalar(name), "Invalid Unicode in JSONPath name");
                        return name;
                    } catch (IOException ex) {
                        throw new IllegalArgumentException("Invalid JSONPath name", ex);
                    }
                }
                if (take('\\')) {
                    require(peek() == quote || "\\/bfnrtu".indexOf(peek()) >= 0, "Invalid JSONPath escape");
                }
                offset++;
            }
            throw new IllegalArgumentException("Unterminated JSONPath name");
        }

        private Long number() {
            spaces();
            if (peek() == ':' || peek() == ']' || peek() == ',') return null;
            long value = Long.parseLong(token(INTEGER));
            require(value >= -9007199254740991L && value <= 9007199254740991L, "JSONPath index out of range");
            spaces();
            return value;
        }

        private String token(Pattern pattern) {
            var matcher = pattern.matcher(input).region(offset, input.length());
            require(matcher.lookingAt(), "Invalid or unsupported JSONPath selector at " + offset);
            offset = matcher.end();
            return matcher.group();
        }

        private void spaces() {
            while (offset < input.length() && " \t\r\n".indexOf(peek()) >= 0) offset++;
        }

        private char peek() {
            return offset < input.length() ? input.charAt(offset) : 0;
        }

        private boolean take(char c) {
            if (peek() != c) return false;
            offset++;
            return true;
        }
    }
}
