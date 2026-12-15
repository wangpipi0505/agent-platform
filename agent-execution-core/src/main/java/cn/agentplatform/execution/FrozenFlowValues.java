package cn.agentplatform.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.NullNode;
import java.math.BigDecimal;
import java.math.MathContext;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Typed template paths and a finite expression whitelist without arbitrary code evaluation. */
final class FrozenFlowValues {
    private static final JsonNodeFactory VALUES = JsonNodeFactory.instance;
    private static final Pattern REFERENCE = Pattern.compile("\\$\\{([^{}]+)}");
    private static final Pattern PART = Pattern.compile("[A-Za-z0-9_-]{1,128}(?:\\[\\*])?");
    private static final Pattern NUMBER = Pattern.compile("[0-9]{1,128}(?:\\.[0-9]{1,128})?");
    private static final Set<String> FUNCTIONS = Set.of("isEmpty", "size", "contains", "toNumber", "toString");
    private static final MathContext MATH = MathContext.DECIMAL128;

    @FunctionalInterface
    interface Expression {
        JsonNode evaluate(JsonNode scope);
    }

    private FrozenFlowValues() {}

    static Expression expression(String text) {
        if (text == null || text.isBlank() || text.length() > 4000) throw invalid();
        var parser = new Parser(text);
        var expression = parser.conditional();
        if (parser.current().kind() != Kind.END) throw invalid();
        return expression;
    }

    static void validateTemplate(JsonNode value) {
        if (value.isContainerNode()) {
            value.forEach(FrozenFlowValues::validateTemplate);
        } else if (value.isTextual()) {
            var matcher = REFERENCE.matcher(value.textValue());
            while (matcher.find()) parts(matcher.group(1));
            if (matcher.replaceAll("").contains("${")) throw invalid();
        }
    }

    static JsonNode resolve(JsonNode value, JsonNode scope) {
        if (value.isObject()) {
            var resolved = VALUES.objectNode();
            value.properties().forEach(entry -> resolved.set(entry.getKey(), resolve(entry.getValue(), scope)));
            return resolved;
        }
        if (value.isArray()) {
            var resolved = VALUES.arrayNode();
            value.forEach(item -> resolved.add(resolve(item, scope)));
            return resolved;
        }
        if (value.isMissingNode()) return NullNode.instance;
        if (!value.isTextual()) return value;
        var matcher = REFERENCE.matcher(value.textValue());
        if (matcher.matches()) return path(scope, matcher.group(1));
        return VALUES.textNode(matcher.replaceAll(match ->
                java.util.regex.Matcher.quoteReplacement(path(scope, match.group(1)).asText("null"))));
    }

    static void validatePath(String path) {
        parts(path);
    }

    static JsonNode path(JsonNode root, String path) {
        return walk(root, parts(path), 0);
    }

    private static List<String> parts(String path) {
        if ("$".equals(path) || "".equals(path)) return List.of();
        if (path == null || path.length() > 1024) throw invalid();
        String normalized = path.startsWith("$.") ? path.substring(2) : path;
        var parts = List.of(normalized.split("\\.", -1));
        if (parts.size() > 32 || parts.stream().anyMatch(part -> !PART.matcher(part).matches())) throw invalid();
        return parts;
    }

    private static JsonNode walk(JsonNode value, List<String> parts, int index) {
        if (index == parts.size()) return value.isMissingNode() ? NullNode.instance : value;
        String field = parts.get(index);
        if (!field.endsWith("[*]")) return walk(value.path(field), parts, index + 1);
        var items = value.path(field.substring(0, field.length() - 3));
        if (!items.isArray()) return NullNode.instance;
        var result = VALUES.arrayNode();
        for (var item : items) {
            var mapped = walk(item, parts, index + 1);
            if (mapped.isArray()) mapped.forEach(result::add);
            else result.add(mapped);
            if (result.size() > 10_000) throw invalid();
        }
        return result;
    }

    private enum Kind { NUMBER, TEXT, REFERENCE, IDENTIFIER, SYMBOL, END }
    private record Token(Kind kind, String text) {}

    private static final class Parser {
        private final List<Token> tokens;
        private int position;
        private int depth;

        private Parser(String expression) {
            tokens = tokenize(expression);
        }

        private Token current() {
            return tokens.get(position);
        }

        private boolean take(String symbol) {
            if (current().kind() != Kind.SYMBOL || !current().text().equals(symbol)) return false;
            position++;
            return true;
        }

        private void expect(String symbol) {
            if (!take(symbol)) throw invalid();
        }

        private Expression conditional() {
            if (++depth > 40) throw invalid();
            try {
                var guard = disjunction();
                if (!take("?")) return guard;
                Expression yes = conditional();
                expect(":");
                Expression no = conditional();
                return scope -> booleanValue(guard.evaluate(scope)) ? yes.evaluate(scope) : no.evaluate(scope);
            } finally {
                depth--;
            }
        }

        private Expression disjunction() {
            var expression = conjunction();
            while (take("||")) {
                var left = expression;
                var right = conjunction();
                expression = scope -> VALUES.booleanNode(booleanValue(left.evaluate(scope))
                        || booleanValue(right.evaluate(scope)));
            }
            return expression;
        }

        private Expression conjunction() {
            var expression = comparison();
            while (take("&&")) {
                var left = expression;
                var right = comparison();
                expression = scope -> VALUES.booleanNode(booleanValue(left.evaluate(scope))
                        && booleanValue(right.evaluate(scope)));
            }
            return expression;
        }

        private Expression comparison() {
            var left = sum();
            String op = current().text();
            if (current().kind() != Kind.SYMBOL || !Set.of("==", "!=", ">", ">=", "<", "<=").contains(op)) return left;
            position++;
            var right = sum();
            return scope -> VALUES.booleanNode(compare(op, left.evaluate(scope), right.evaluate(scope)));
        }

        private Expression sum() {
            var expression = term();
            while (current().kind() == Kind.SYMBOL && Set.of("+", "-").contains(current().text())) {
                String op = current().text();
                position++;
                var left = expression;
                var right = term();
                expression = scope -> arithmetic(op, left.evaluate(scope), right.evaluate(scope));
            }
            return expression;
        }

        private Expression term() {
            var expression = unary();
            while (current().kind() == Kind.SYMBOL && Set.of("*", "/", "%").contains(current().text())) {
                String op = current().text();
                position++;
                var left = expression;
                var right = unary();
                expression = scope -> arithmetic(op, left.evaluate(scope), right.evaluate(scope));
            }
            return expression;
        }

        private Expression unary() {
            if (take("!")) {
                var value = unary();
                return scope -> VALUES.booleanNode(!booleanValue(value.evaluate(scope)));
            }
            if (take("-")) {
                var value = unary();
                return scope -> VALUES.numberNode(number(value.evaluate(scope)).negate(MATH));
            }
            return primary();
        }

        private Expression primary() {
            Token token = current();
            if (take("(")) {
                var expression = conditional();
                expect(")");
                return expression;
            }
            if (take("[")) {
                var expressions = new ArrayList<Expression>();
                if (!take("]")) {
                    do expressions.add(conditional());
                    while (take(","));
                    expect("]");
                }
                return scope -> {
                    var result = VALUES.arrayNode();
                    expressions.forEach(item -> result.add(item.evaluate(scope)));
                    return result;
                };
            }
            position++;
            return switch (token.kind()) {
                case NUMBER -> literal(VALUES.numberNode(new BigDecimal(token.text())));
                case TEXT -> literal(VALUES.textNode(token.text()));
                case REFERENCE -> {
                    var path = parts(token.text());
                    yield scope -> walk(scope, path, 0);
                }
                case IDENTIFIER -> switch (token.text()) {
                    case "true" -> literal(VALUES.booleanNode(true));
                    case "false" -> literal(VALUES.booleanNode(false));
                    case "null" -> literal(NullNode.instance);
                    default -> function(token.text());
                };
                default -> throw invalid();
            };
        }

        private Expression function(String name) {
            if (!FUNCTIONS.contains(name)) throw invalid();
            expect("(");
            var first = conditional();
            if ("contains".equals(name)) {
                expect(",");
                var second = conditional();
                expect(")");
                return scope -> VALUES.booleanNode(contains(first.evaluate(scope), second.evaluate(scope)));
            }
            expect(")");
            return scope -> builtin(name, first.evaluate(scope));
        }
    }

    private static List<Token> tokenize(String expression) {
        var tokens = new ArrayList<Token>();
        for (int index = 0; index < expression.length();) {
            char current = expression.charAt(index);
            if (Character.isWhitespace(current)) {
                index++;
                continue;
            }
            if (tokens.size() >= 256) throw invalid();
            int start = index++;
            if (current == '$' && index < expression.length() && expression.charAt(index) == '{') {
                int end = expression.indexOf('}', index + 1);
                if (end < 0) throw invalid();
                tokens.add(new Token(Kind.REFERENCE, expression.substring(index + 1, end)));
                index = end + 1;
            } else if (current == '\'' || current == '"') {
                var text = new StringBuilder();
                boolean closed = false;
                while (index < expression.length()) {
                    char next = expression.charAt(index++);
                    if (next == current) {
                        if (index < expression.length() && expression.charAt(index) == current) {
                            text.append(current);
                            index++;
                        } else {
                            closed = true;
                            break;
                        }
                    } else if (next == '\\') {
                        if (index == expression.length()) throw invalid();
                        char escaped = expression.charAt(index++);
                        text.append(switch (escaped) {
                            case 'n' -> '\n';
                            case 'r' -> '\r';
                            case 't' -> '\t';
                            case '\\', '\'', '"' -> escaped;
                            default -> throw invalid();
                        });
                    } else {
                        text.append(next);
                    }
                }
                if (!closed) throw invalid();
                tokens.add(new Token(Kind.TEXT, text.toString()));
            } else if (current >= '0' && current <= '9') {
                while (index < expression.length() && ("0123456789.".indexOf(expression.charAt(index)) >= 0)) index++;
                String text = expression.substring(start, index);
                if (!NUMBER.matcher(text).matches()) throw invalid();
                tokens.add(new Token(Kind.NUMBER, text));
            } else if (Character.isLetter(current) || current == '_') {
                while (index < expression.length()
                        && (Character.isLetterOrDigit(expression.charAt(index)) || expression.charAt(index) == '_')) index++;
                tokens.add(new Token(Kind.IDENTIFIER, expression.substring(start, index)));
            } else if ("=!<>|&()[],:?+-*/%".indexOf(current) >= 0) {
                if (index < expression.length()
                        && Set.of("==", "!=", "<=", ">=", "||", "&&").contains(expression.substring(start, index + 1))) index++;
                tokens.add(new Token(Kind.SYMBOL, expression.substring(start, index)));
            } else {
                throw invalid();
            }
        }
        tokens.add(new Token(Kind.END, ""));
        return List.copyOf(tokens);
    }

    private static Expression literal(JsonNode value) {
        return ignored -> value;
    }

    private static boolean booleanValue(JsonNode value) {
        if (value.isNull()) return false;
        if (!value.isBoolean()) throw invalid();
        return value.booleanValue();
    }

    private static boolean compare(String op, JsonNode left, JsonNode right) {
        if ("==".equals(op) || "!=".equals(op)) {
            boolean equal = left.isNumber() && right.isNumber() ? number(left).compareTo(number(right)) == 0 : left.equals(right);
            return "==".equals(op) == equal;
        }
        if (left.isNull() || right.isNull()) return false;
        int compared;
        if (left.isNumber() && right.isNumber()) compared = number(left).compareTo(number(right));
        else if (left.isTextual() && right.isTextual()) compared = left.textValue().compareTo(right.textValue());
        else throw invalid();
        return switch (op) {
            case ">" -> compared > 0;
            case ">=" -> compared >= 0;
            case "<" -> compared < 0;
            case "<=" -> compared <= 0;
            default -> throw invalid();
        };
    }

    private static JsonNode arithmetic(String op, JsonNode left, JsonNode right) {
        if ("+".equals(op) && left.isTextual() && right.isTextual()) {
            String text = left.textValue() + right.textValue();
            if (text.length() > 65_536) throw invalid();
            return VALUES.textNode(text);
        }
        BigDecimal first = number(left);
        BigDecimal second = number(right);
        try {
            return VALUES.numberNode(switch (op) {
                case "+" -> first.add(second, MATH);
                case "-" -> first.subtract(second, MATH);
                case "*" -> first.multiply(second, MATH);
                case "/" -> first.divide(second, MATH);
                case "%" -> first.remainder(second, MATH);
                default -> throw invalid();
            });
        } catch (ArithmeticException invalidNumber) {
            throw invalid();
        }
    }

    private static JsonNode builtin(String name, JsonNode value) {
        return switch (name) {
            case "isEmpty" -> VALUES.booleanNode(value.isNull() || value.isContainerNode() && value.isEmpty()
                    || value.isTextual() && value.textValue().isEmpty());
            case "size" -> {
                if (!value.isTextual() && !value.isContainerNode()) throw invalid();
                yield VALUES.numberNode(value.isTextual() ? value.textValue().length() : value.size());
            }
            case "toNumber" -> {
                if (value.isNumber()) yield VALUES.numberNode(number(value));
                var text = value.textValue();
                if (text == null || !NUMBER.matcher(text.startsWith("-") ? text.substring(1) : text).matches()) throw invalid();
                yield VALUES.numberNode(new BigDecimal(text));
            }
            case "toString" -> VALUES.textNode(value.isNull() ? "" : value.isTextual() ? value.textValue() : value.toString());
            default -> throw invalid();
        };
    }

    private static boolean contains(JsonNode collection, JsonNode search) {
        if (collection.isArray()) {
            for (var item : collection) if (compare("==", item, search)) return true;
            return false;
        }
        if (collection.isTextual() && search.isTextual()) return collection.textValue().contains(search.textValue());
        return false;
    }

    private static BigDecimal number(JsonNode value) {
        if (!value.isNumber()) throw invalid();
        var decimal = value.decimalValue();
        if (decimal.precision() > 256 || Math.abs((long) decimal.scale()) > 256) throw invalid();
        return decimal;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("FLOW_EXPRESSION_INVALID");
    }
}
