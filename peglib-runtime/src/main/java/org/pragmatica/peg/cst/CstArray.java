package org.pragmatica.peg.cst;

import java.util.PrimitiveIterator;
import java.util.Set;
import java.util.Spliterator;
import java.util.Spliterators;
import java.util.function.IntConsumer;
import java.util.stream.IntStream;
import java.util.stream.StreamSupport;

import org.pragmatica.peg.token.TokenArray;


/**
 * Phase B.1 — flat-array CST data structure for the 0.6.0 pipeline.
 *
 * <p>Per spec §3.5, every parse produces one {@code CstArray}: the input string, the lex
 * output ({@link TokenArray}), and a single packed {@code int[]} of {@value #NODE_STRIDE}
 * ints per node. No per-node records, no list allocations on the data path. The shape is
 * read-only after {@link CstArrayBuilder#build}.
 *
 * <p>Each node occupies eight slots: parent, kind, firstToken, lastToken, firstChild,
 * nextSibling, flags, reserved. The last slot holds the node's prior reach (see {@link #priorReachAt}).
 *
 * <p>Trivia handling (§3.6) is purely positional: trivia tokens live in the underlying
 * {@code TokenArray}, and the helpers {@link #leadingTriviaTokens(int)} /
 * {@link #trailingTriviaTokens(int)} simply scan the token stream around a node's span.
 */
/*
 * Parse hot path — imperative by design.
 *
 * JBCT-PAT-01 (raw loops) and JBCT-UTIL-02 (Verify.Is:: predicates) are suppressed for this
 * class as a deliberate policy, not an oversight. These methods run per-token / per-node on
 * every parse, and this is the most correctness-critical code in the project: a mechanical
 * rewrite to functional iteration would carry real regression risk for no user-visible gain.
 *
 * Note the honest framing: this is NOT a claim that streams measure slower here — nobody has
 * profiled that, and per the project's "profile-first, theorize never" rule such a claim would
 * be worth little. The argument is risk-versus-benefit, and it stands on that alone. If the
 * rewrite is ever attempted, bench it (Java25ParseBenchmark / Java25LargeFixturesBenchmark
 * from peglib-core/) rather than assuming either direction.
 */
@SuppressWarnings({"JBCT-PAT-01", "JBCT-UTIL-02"})
public final class CstArray {
    public static final int NODE_STRIDE = 8;
    public static final int FLAG_ERROR = 1;
    public static final int NO_NODE = -1;
    private static final int OFFSET_PARENT = 0;
    private static final int OFFSET_KIND = 1;
    private static final int OFFSET_FIRST_TOKEN = 2;
    private static final int OFFSET_LAST_TOKEN = 3;
    private static final int OFFSET_FIRST_CHILD = 4;
    private static final int OFFSET_NEXT_SIBLING = 5;
    private static final int OFFSET_FLAGS = 6;
    private static final int OFFSET_RESERVED = 7;

    private final String input;
    private final TokenArray tokens;
    private final int[] nodes;
    private final int nodeCount;
    private final String[] ruleTable;
    private final int rootIndex;

    public CstArray(String input, TokenArray tokens, int[] nodes, int nodeCount, String[] ruleTable, int rootIndex) {
        // Internal package constructor: callers (CstArrayBuilder, splice helpers)
        // pass already-validated inputs. Defensive checks omitted by JBCT policy.
        this.input = input;
        this.tokens = tokens;
        this.nodes = nodes;
        this.nodeCount = nodeCount;
        this.ruleTable = ruleTable;
        this.rootIndex = rootIndex;
    }

    public int nodeCount() {
        return nodeCount;
    }

    public int rootIndex() {
        return rootIndex;
    }

    public TokenArray tokens() {
        return tokens;
    }

    public String input() {
        return input;
    }

    public String[] ruleTable() {
        return ruleTable;
    }

    public int kindAt(int nodeIdx) {
        checkIndex(nodeIdx);

        return nodes[nodeIdx * NODE_STRIDE + OFFSET_KIND];
    }

    public String kindNameAt(int nodeIdx) {
        var k = kindAt(nodeIdx);

        if (k < 0 || k >= ruleTable.length) {
            return "<kind:" + k + ">";
        }

        return ruleTable[k];
    }

    public int firstChildAt(int nodeIdx) {
        checkIndex(nodeIdx);

        return nodes[nodeIdx * NODE_STRIDE + OFFSET_FIRST_CHILD];
    }

    public int nextSiblingAt(int nodeIdx) {
        checkIndex(nodeIdx);

        return nodes[nodeIdx * NODE_STRIDE + OFFSET_NEXT_SIBLING];
    }

    public int parentAt(int nodeIdx) {
        checkIndex(nodeIdx);

        return nodes[nodeIdx * NODE_STRIDE + OFFSET_PARENT];
    }

    public int firstTokenAt(int nodeIdx) {
        checkIndex(nodeIdx);

        return nodes[nodeIdx * NODE_STRIDE + OFFSET_FIRST_TOKEN];
    }

    public int lastTokenAt(int nodeIdx) {
        checkIndex(nodeIdx);

        return nodes[nodeIdx * NODE_STRIDE + OFFSET_LAST_TOKEN];
    }

    public int flagsAt(int nodeIdx) {
        checkIndex(nodeIdx);

        return nodes[nodeIdx * NODE_STRIDE + OFFSET_FLAGS];
    }

    public int reservedAt(int nodeIdx) {
        checkIndex(nodeIdx);

        return nodes[nodeIdx * NODE_STRIDE + OFFSET_RESERVED];
    }

    /**
     * One past the furthest token that parse work thrown away before this node began had looked at: a
     * failed alternative, optional or repetition, or a predicate of either kind. {@code 0} when none did.
     * An edit whose first changed token lies below this value may change that work's outcome, and with it
     * whether this node exists at all, so re-parsing the node alone is not enough (issue #51). Work that was
     * kept can also look without backtracking, when a guard holds; that look is at its own position, at most
     * this node's first token, which the value does not cover. Nodes the
     * generated parser did not begin, such as {@code _ROOT} and error nodes, carry {@code 0}. Stored in
     * the reserved slot, so {@link #reservedAt} returns the same value.
     */
    public int priorReachAt(int nodeIdx) {
        return reservedAt(nodeIdx);
    }

    public boolean isError(int nodeIdx) {
        return (flagsAt(nodeIdx) & FLAG_ERROR) != 0;
    }

    public int spanStart(int nodeIdx) {
        var first = firstTokenAt(nodeIdx);

        if (first < 0 || first >= tokens.count()) {
            return input.length();
        }

        return tokens.startAt(first);
    }

    public int spanEnd(int nodeIdx) {
        var last = lastTokenAt(nodeIdx);

        if (last < 0 || last >= tokens.count()) {
            return spanStart(nodeIdx);
        }

        return tokens.endAt(last);
    }

    public CharSequence textAt(int nodeIdx) {
        return input.subSequence(spanStart(nodeIdx), spanEnd(nodeIdx));
    }

    public IntStream leadingTriviaTokens(int nodeIdx) {
        var first = firstTokenAt(nodeIdx);

        if (first <= 0 || first > tokens.count()) {
            return IntStream.empty();
        }

        var start = first - 1;

        while (start >= 0 && tokens.isTrivia(start)) {
            start--;
        }

        var begin = start + 1;

        if (begin >= first) {
            return IntStream.empty();
        }

        return IntStream.range(begin, first);
    }

    public IntStream trailingTriviaTokens(int nodeIdx) {
        var last = lastTokenAt(nodeIdx);
        var total = tokens.count();

        if (last < 0 || last >= total) {
            return IntStream.empty();
        }

        var begin = last + 1;
        var end = begin;

        while (end < total && tokens.isTrivia(end)) {
            end++;
        }

        if (begin >= end) {
            return IntStream.empty();
        }

        return IntStream.range(begin, end);
    }

    public CharSequence leadingTriviaText(int nodeIdx) {
        return concatTokenText(leadingTriviaTokens(nodeIdx));
    }

    public CharSequence trailingTriviaText(int nodeIdx) {
        return concatTokenText(trailingTriviaTokens(nodeIdx));
    }

    public IntStream children(int nodeIdx) {
        var first = firstChildAt(nodeIdx);

        if (first == NO_NODE) {
            return IntStream.empty();
        }

        return StreamSupport.intStream(Spliterators.spliteratorUnknownSize(new SiblingIterator(first),
                                                                           Spliterator.ORDERED | Spliterator.NONNULL),
                                       false);
    }

    public IntStream descendants(int nodeIdx) {
        checkIndex(nodeIdx);

        return StreamSupport.intStream(Spliterators.spliteratorUnknownSize(new DescendantIterator(nodeIdx),
                                                                           Spliterator.ORDERED | Spliterator.NONNULL),
                                       false);
    }

    public CstNode viewAt(int nodeIdx) {
        if (isError(nodeIdx)) {
            return new CstNode.Error(nodeIdx, this);
        }

        if (firstChildAt(nodeIdx) != NO_NODE) {
            return new CstNode.Branch(nodeIdx, this);
        }

        return new CstNode.Leaf(nodeIdx, this);
    }

    /**
     * Phase D.1 — find the smallest CST node enclosing {@code offset} whose rule name is
     * a member of {@code checkpointRules}. Returns {@link #NO_NODE} when no enclosing
     * checkpoint exists (offset outside the root span, or no ancestor's rule matches).
     *
     * <p>Used by the incremental engine to locate the smallest subtree that may need
     * re-parsing after an edit (see {@code IncrementalParser}, which lives in peglib-core and so
     * cannot be linked from this module). The D.1.1 implementation of that engine still performs a full
     * reparse; checkpoint-driven partial reparse is the D.1.2 follow-up.
     */
    public int findCheckpointAncestor(int offset, Set<String> checkpointRules) {
        if (nodeCount == 0 || rootIndex == NO_NODE) {
            return NO_NODE;
        }

        if (offset < spanStart(rootIndex) || offset >= spanEnd(rootIndex)) {
            return NO_NODE;
        }

        var current = rootIndex;

        outer : while (true) {
            var child = firstChildAt(current);

            while (child != NO_NODE) {
                if (offset >= spanStart(child) && offset < spanEnd(child)) {
                    current = child;
                    continue outer;
                }

                child = nextSiblingAt(child);
            }

            break;
        }
        var node = current;

        while (node != NO_NODE) {
            var k = kindAt(node);

            if (k >= 0 && k < ruleTable.length && checkpointRules.contains(ruleTable[k])) {
                return node;
            }

            node = parentAt(node);
        }

        return NO_NODE;
    }

    /**
     * Phase D.1.1 — replace the subtree rooted at {@code oldNodeIdx} with
     * {@code newSubtree}, returning a freshly built {@link CstArray}.
     *
     * <p>SIMPLE-FIRST implementation: rebuilds the entire CST via depth-first
     * traversal through a {@link CstArrayBuilder}. The cost is O(N) in the total
     * node count of the result. A future optimisation (D.1.2 or later) would
     * splice in place, copying only nodes whose indices change.
     *
     * <p>Token-index handling: the spliced subtree spans tokens
     * {@code [oldFirst, oldLast]} in the old token array; the new subtree
     * occupies the same starting token index but contains
     * {@code (oldLast - oldFirst + 1) + tokenDelta} tokens. Token references
     * outside the spliced range are remapped:
     * <ul>
     *   <li>{@code firstToken > oldLast}: shifted by {@code tokenDelta}.</li>
     *   <li>{@code lastToken >= oldLast}: shifted by {@code tokenDelta}.</li>
     *   <li>Otherwise: copied verbatim (descendants entirely before the splice;
     *       and ancestor first-tokens that lie within or before the splice
     *       range, which keep their textual position).</li>
     * </ul>
     *
     * @param oldNodeIdx index of the node in this CST to replace
     * @param newSubtree freshly parsed CST whose {@link #rootIndex()} is the
     *     replacement subtree (the entire CST is taken as the new subtree)
     * @param newTokens  token array for the result CST; typically the output of
     *     {@link org.pragmatica.peg.token.TokenArray#spliceLex(
     *     org.pragmatica.peg.token.LexFn, int, int, String) TokenArray.spliceLex}
     * @param tokenDelta {@code newTokens.count() - this.tokens().count()};
     *     equivalently the change in size of the spliced subtree's token span
     */
    public CstArray spliceSubtree(int oldNodeIdx, CstArray newSubtree, TokenArray newTokens, int tokenDelta) {
        // No null check on newSubtree: it is required, no caller passes null, and the javadoc
        // never gave null a meaning. A caller that genuinely wants to delete a subtree passes
        // NO_NODE explicitly through the six-argument overload below, so nothing is lost.
        return spliceSubtree(oldNodeIdx, newSubtree, newSubtree.rootIndex(), newTokens, tokenDelta,
        /* absoluteTokenIndices */
        false);
    }

    /**
     * Phase D.1.2 overload — splice a subtree whose root is {@code newSubtreeRoot}
     * (rather than {@code newSubtree.rootIndex()}) and whose token references may
     * already be absolute indices into {@code newTokens}.
     *
     * <p>The {@code absoluteTokenIndices} flag matters when the new subtree was
     * parsed by the generated parser's {@code parseRuleFrom} entry point: in that
     * path the parser shares the merged {@link TokenArray} with the larger CST
     * so token indices on the freshly built subtree are already correct, and we
     * MUST NOT shift them by {@code oldFirst}. The legacy D.1.1 path constructs
     * the subtree from a standalone token array and therefore needs the shift.
     */
    public CstArray spliceSubtree(int oldNodeIdx,
                                  CstArray newSubtree,
                                  int newSubtreeRoot,
                                  TokenArray newTokens,
                                  int tokenDelta,
                                  boolean absoluteTokenIndices) {
        return spliceSubtree(oldNodeIdx, newSubtree, newSubtreeRoot, newTokens, tokenDelta, absoluteTokenIndices, 0, 0);
    }

    /**
     * Issue #51 overload — as above, and keeps every node's {@link #priorReachAt} true in the result.
     * Copied nodes keep theirs, moved by {@code tokenDelta} where it points past the old subtree. Nodes of the
     * new subtree get at least {@code graftFloor}: the replaced node's own prior reach, which was looked at
     * before the subtree began and which a parse of the subtree alone cannot see. Nodes that began after the
     * subtree, in parse order, get at least {@code afterFloor}: how far the new subtree's own thrown-away work looked, in the new
     * token array, since in a full parse that work happens before they begin.
     */
    public CstArray spliceSubtree(int oldNodeIdx,
                                  CstArray newSubtree,
                                  int newSubtreeRoot,
                                  TokenArray newTokens,
                                  int tokenDelta,
                                  boolean absoluteTokenIndices,
                                  int graftFloor,
                                  int afterFloor) {
        // Internal helper: callers (IncrementalParser, tests) pass validated inputs.
        var oldFirst = firstTokenAt(oldNodeIdx);
        var oldLast = lastTokenAt(oldNodeIdx);
        var tokenBaseShift = absoluteTokenIndices
                             ? 0
                             : oldFirst;
        var builder = new CstArrayBuilder(newTokens.input(), newTokens, ruleTable);
        var newRoot = rebuildWithSubtree(builder,
                                         this,
                                         rootIndex,
                                         oldNodeIdx,
                                         oldFirst,
                                         oldLast,
                                         newSubtree,
                                         newSubtreeRoot,
                                         tokenDelta,
                                         tokenBaseShift,
                                         graftFloor,
                                         afterFloor,
                                         new boolean[1],
                                         NO_NODE);

        return builder.build(newRoot);
    }

    /**
     * Walks the old CST in DFS pre-order through {@code builder}. When the walk
     * reaches {@code targetOldIdx}, the new subtree is grafted in; otherwise the
     * current node is copied with token indices remapped per the rules in
     * {@link #spliceSubtree}.
     */
    private static int rebuildWithSubtree(CstArrayBuilder builder,
                                          CstArray oldCst,
                                          int currentOldIdx,
                                          int targetOldIdx,
                                          int oldFirst,
                                          int oldLast,
                                          CstArray newSubtree,
                                          int newSubtreeRoot,
                                          int tokenDelta,
                                          int tokenBaseShift,
                                          int graftFloor,
                                          int afterFloor,
                                          boolean[] grafted,
                                          int parentNewIdx) {
        if (currentOldIdx == targetOldIdx) {
            var newIdx = copySubtreeIntoBuilder(builder,
                                                newSubtree,
                                                newSubtreeRoot,
                                                parentNewIdx,
                                                tokenBaseShift,
                                                graftFloor);

            grafted[0] = true;

            return newIdx;
        }

        var kind = oldCst.kindAt(currentOldIdx);
        var firstTok = oldCst.firstTokenAt(currentOldIdx);
        var lastTok = oldCst.lastTokenAt(currentOldIdx);
        var newFirst = (firstTok > oldLast)
                       ? firstTok + tokenDelta
                       : firstTok;
        var newLast = (lastTok >= oldLast)
                      ? lastTok + tokenDelta
                      : lastTok;
        // Prior reach is one past a token index: it moves with the tokens when it points past the old subtree.
        var reach = oldCst.priorReachAt(currentOldIdx);
        var movedReach = reach > oldLast + 1
                         ? reach + tokenDelta
                         : reach;
        // "After the subtree" is parse order: this walk is pre-order, which is the order nodes began in, so a node
        // reached once the graft is done began after it. Token order is not enough: a zero-width subtree ends at
        // the token where the next node begins.
        var newReach = grafted[0]
                       ? Math.max(movedReach, afterFloor)
                       : movedReach;
        var thisIdx = builder.beginNode(kind, newFirst, parentNewIdx, newReach);

        if (oldCst.isError(currentOldIdx)) {
            builder.setFlag(thisIdx, FLAG_ERROR);
        }

        var child = oldCst.firstChildAt(currentOldIdx);

        while (child != NO_NODE) {
            rebuildWithSubtree(builder,
                               oldCst,
                               child,
                               targetOldIdx,
                               oldFirst,
                               oldLast,
                               newSubtree,
                               newSubtreeRoot,
                               tokenDelta,
                               tokenBaseShift,
                               graftFloor,
                               afterFloor,
                               grafted,
                               thisIdx);
            child = oldCst.nextSiblingAt(child);
        }

        builder.endNode(thisIdx, newLast);

        return thisIdx;
    }

    /**
     * Copies {@code newSubtree[srcRoot]} (and all descendants) under {@code parentNewIdx}
     * in {@code builder}. Token indices in the new subtree are stored relative to the
     * new subtree's own token array (which starts at byte position {@code 0}); they map
     * directly into the merged token array's {@code [oldFirst, oldFirst + newCount)}
     * window because {@link CstArrayBuilder#build} treats them as opaque indices into
     * its supplied {@link TokenArray}.
     *
     * <p>Wait — we must shift: the new subtree was parsed standalone (its tokens are
     * indexed [0, newCount)), but in the result CST those tokens occupy positions
     * {@code [oldFirst, oldFirst + newCount)}. Therefore every token reference in the
     * new subtree gets shifted by {@code +oldFirst}.
     */
    private static int copySubtreeIntoBuilder(CstArrayBuilder builder,
                                              CstArray newSubtree,
                                              int srcIdx,
                                              int parentNewIdx,
                                              int tokenBaseShift,
                                              int floor) {
        var kind = newSubtree.kindAt(srcIdx);
        var firstTok = newSubtree.firstTokenAt(srcIdx) + tokenBaseShift;
        var lastTok = newSubtree.lastTokenAt(srcIdx) + tokenBaseShift;
        var reach = newSubtree.priorReachAt(srcIdx);
        var shiftedReach = reach == 0
                           ? 0
                           : reach + tokenBaseShift;
        var thisIdx = builder.beginNode(kind, firstTok, parentNewIdx, Math.max(shiftedReach, floor));

        if (newSubtree.isError(srcIdx)) {
            builder.setFlag(thisIdx, FLAG_ERROR);
        }

        var child = newSubtree.firstChildAt(srcIdx);

        while (child != NO_NODE) {
            copySubtreeIntoBuilder(builder, newSubtree, child, thisIdx, tokenBaseShift, floor);
            child = newSubtree.nextSiblingAt(child);
        }

        builder.endNode(thisIdx, lastTok);

        return thisIdx;
    }

    /**
     * Round-trip reconstruction: append every token's text in order. Equals {@link #input()}
     * byte-for-byte when the lexer covered the whole input (the Phase B gate).
     */
    public String reconstruct() {
        var sb = new StringBuilder(input.length());

        for (var i = 0; i < tokens.count(); i++) {
            sb.append(tokens.textAt(i));
        }

        return sb.toString();
    }

    private CharSequence concatTokenText(IntStream stream) {
        var sb = new StringBuilder();

        stream.forEach((IntConsumer) i -> sb.append(tokens.textAt(i)));

        return sb;
    }

    @SuppressWarnings("JBCT-RET-01")
    private void checkIndex(int nodeIdx) {}

    private final class SiblingIterator implements PrimitiveIterator.OfInt {
        private int next;

        SiblingIterator(int first) {
            this.next = first;
        }

        @Override
        public boolean hasNext() {
            return next != NO_NODE;
        }

        @Override
        public int nextInt() {
            // Caller must check hasNext() per Iterator contract.
            var current = next;

            next = nodes[current * NODE_STRIDE + OFFSET_NEXT_SIBLING];

            return current;
        }
    }

    private final class DescendantIterator implements PrimitiveIterator.OfInt {
        private int[] stack;
        private int top;

        DescendantIterator(int root) {
            this.stack = new int[Math.max(8, Math.min(nodeCount, 32))];
            this.top = 0;
            this.stack[top++] = root;
        }

        @Override
        public boolean hasNext() {
            return top > 0;
        }

        @Override
        public int nextInt() {
            // Caller must check hasNext() per Iterator contract.
            var current = stack[--top];

            pushReversed(current);

            return current;
        }

        private void pushReversed(int parent) {
            var first = nodes[parent * NODE_STRIDE + OFFSET_FIRST_CHILD];

            if (first == NO_NODE) {
                return;
            }

            var head = top;
            var c = first;

            while (c != NO_NODE) {
                ensureCapacity(top + 1);
                stack[top++] = c;
                c = nodes[c * NODE_STRIDE + OFFSET_NEXT_SIBLING];
            }

            var i = head;
            var j = top - 1;

            while (i < j) {
                var tmp = stack[i];

                stack[i] = stack[j];
                stack[j] = tmp;
                i++;
                j--;
            }
        }

        private void ensureCapacity(int required) {
            if (required <= stack.length) {
                return;
            }

            var newCap = stack.length;

            while (newCap < required) {
                newCap = newCap << 1;
                if (newCap < 0) {
                    newCap = Integer.MAX_VALUE - 8;
                }
            }

            stack = java.util.Arrays.copyOf(stack, newCap);
        }
    }
}
