package com.hsbc.cmb.hk.dbb.automation.framework.route.dsl.websocket;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * WebSocket glob 的 epsilon-NFA 表示：用于在注册阶段精确判断两条 glob 的语言交集是否为空。
 *
 * <p>支持与 {@link WebSocketUrlMatcher#globToRegex(String)} 一致的语法：字面量、反斜杠转义、
 * 单星号 {@code *}（不跨 {@code /}）、双星号 {@code **}（跨路径）、{@code ** /} 特殊语义、
 * 单字符 {@code ?} 与无嵌套花括号 {@code {a,b}}。通过两个 NFA 的状态乘积 BFS 判断是否存在
 * 同时被双方接受的字符串，从而避免 witness 抽样漏检。</p>
 */
final class WebSocketGlobNfa {

    private enum Kind { LITERAL, NON_SLASH, ANY }

    private static final class Transition {
        private final int to;
        private final Kind kind;
        private final char literal;

        private Transition(int to, Kind kind, char literal) {
            this.to = to;
            this.kind = kind;
            this.literal = literal;
        }
    }

    private final List<List<Integer>> eps;
    private final List<List<Transition>> transitions;
    private final int start;
    private final int accept;
    private final List<List<Integer>> closures;

    private WebSocketGlobNfa(List<List<Integer>> eps, List<List<Transition>> transitions,
                             int start, int accept) {
        this.eps = eps;
        this.transitions = transitions;
        this.start = start;
        this.accept = accept;
        this.closures = computeClosures();
    }

    /** 编译已通过语法校验的 glob。 */
    static WebSocketGlobNfa compile(String glob) {
        return new Builder(glob).build();
    }

    /** 判断两个 glob 语言的交集是否非空。 */
    boolean intersects(WebSocketGlobNfa other) {
        boolean[][] visited = new boolean[closures.size()][other.closures.size()];
        Deque<int[]> queue = new ArrayDeque<>();
        enqueueClosureProduct(start, other.start, visited, queue, other);
        while (!queue.isEmpty()) {
            int[] pair = queue.removeFirst();
            int leftState = pair[0];
            int rightState = pair[1];
            if (leftState == accept && rightState == other.accept) {
                return true;
            }
            for (Transition leftTransition : transitions.get(leftState)) {
                for (Transition rightTransition : other.transitions.get(rightState)) {
                    if (compatible(leftTransition, rightTransition)) {
                        enqueueClosureProduct(leftTransition.to, rightTransition.to,
                                visited, queue, other);
                    }
                }
            }
        }
        return false;
    }

    private void enqueueClosureProduct(int leftState, int rightState, boolean[][] visited,
                                       Deque<int[]> queue, WebSocketGlobNfa other) {
        for (int leftClosure : closures.get(leftState)) {
            for (int rightClosure : other.closures.get(rightState)) {
                if (!visited[leftClosure][rightClosure]) {
                    visited[leftClosure][rightClosure] = true;
                    queue.addLast(new int[] {leftClosure, rightClosure});
                }
            }
        }
    }

    private static boolean compatible(Transition left, Transition right) {
        if (left.kind == Kind.LITERAL) {
            return accepts(right, left.literal);
        }
        if (right.kind == Kind.LITERAL) {
            return accepts(left, right.literal);
        }
        return true;
    }

    private static boolean accepts(Transition transition, char value) {
        return switch (transition.kind) {
            case LITERAL -> transition.literal == value;
            case NON_SLASH -> value != '/';
            case ANY -> true;
        };
    }

    private List<List<Integer>> computeClosures() {
        List<List<Integer>> result = new ArrayList<>(eps.size());
        for (int state = 0; state < eps.size(); state++) {
            LinkedHashSet<Integer> seen = new LinkedHashSet<>();
            Deque<Integer> stack = new ArrayDeque<>();
            stack.push(state);
            while (!stack.isEmpty()) {
                int current = stack.pop();
                if (seen.add(current)) {
                    for (int next : eps.get(current)) {
                        stack.push(next);
                    }
                }
            }
            result.add(List.copyOf(seen));
        }
        return List.copyOf(result);
    }

    private static final class Builder {
        private final String glob;
        private final List<List<Integer>> eps = new ArrayList<>();
        private final List<List<Transition>> transitions = new ArrayList<>();
        private int cursor;

        private Builder(String glob) {
            this.glob = glob;
        }

        private WebSocketGlobNfa build() {
            int startState = newState();
            int acceptState = compileSequence(startState, false);
            return new WebSocketGlobNfa(eps, transitions, startState, acceptState);
        }

        private int newState() {
            int id = eps.size();
            eps.add(new ArrayList<>());
            transitions.add(new ArrayList<>());
            return id;
        }

        private void epsilon(int from, int to) {
            eps.get(from).add(to);
        }

        private void transition(int from, int to, Kind kind, char literal) {
            transitions.get(from).add(new Transition(to, kind, literal));
        }

        private int compileSequence(int startState, boolean stopAtDelimiter) {
            int current = startState;
            while (cursor < glob.length()) {
                char c = glob.charAt(cursor);
                if (stopAtDelimiter && (c == ',' || c == '}')) {
                    return current;
                }
                if (c == '\\' && cursor + 1 < glob.length()) {
                    char literal = glob.charAt(cursor + 1);
                    cursor += 2;
                    current = literalState(current, literal);
                    continue;
                }
                if (c == '*') {
                    int starStart = cursor;
                    while (cursor < glob.length() && glob.charAt(cursor) == '*') {
                        cursor++;
                    }
                    if (cursor - starStart > 1) {
                        if (cursor < glob.length() && glob.charAt(cursor) == '/') {
                            boolean beforeSlash = starStart > 0
                                    && glob.charAt(starStart - 1) == '/';
                            cursor++;
                            current = starStarSlashState(current, beforeSlash);
                        } else {
                            current = starStarState(current);
                        }
                    } else {
                        current = starState(current);
                    }
                    continue;
                }
                if (c == '?') {
                    cursor++;
                    current = questionState(current);
                    continue;
                }
                if (c == '{') {
                    cursor++;
                    current = alternationState(current);
                    continue;
                }
                cursor++;
                current = literalState(current, c);
            }
            return current;
        }

        private int alternationState(int startState) {
            int end = newState();
            while (true) {
                int branchStart = newState();
                epsilon(startState, branchStart);
                int branchEnd = compileSequence(branchStart, true);
                epsilon(branchEnd, end);
                if (cursor < glob.length() && glob.charAt(cursor) == ',') {
                    cursor++;
                    continue;
                }
                if (cursor < glob.length() && glob.charAt(cursor) == '}') {
                    cursor++;
                }
                break;
            }
            return end;
        }

        private int literalState(int current, char literal) {
            int next = newState();
            transition(current, next, Kind.LITERAL, literal);
            return next;
        }

        private int questionState(int current) {
            int next = newState();
            transition(current, next, Kind.NON_SLASH, 'a');
            return next;
        }

        private int starState(int current) {
            int next = newState();
            epsilon(current, next);
            transition(current, current, Kind.NON_SLASH, 'a');
            return next;
        }

        private int starStarState(int current) {
            int next = newState();
            epsilon(current, next);
            transition(current, current, Kind.ANY, 'a');
            return next;
        }

        private int starStarSlashState(int current, boolean beforeSlash) {
            int next = newState();
            if (beforeSlash) {
                epsilon(current, next);
                int consumed = newState();
                transition(current, consumed, Kind.ANY, 'a');
                transition(consumed, consumed, Kind.ANY, 'a');
                transition(consumed, next, Kind.LITERAL, '/');
            } else {
                transition(current, current, Kind.ANY, 'a');
                transition(current, next, Kind.LITERAL, '/');
            }
            return next;
        }
    }
}