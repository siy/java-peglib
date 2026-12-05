package org.pragmatica.peg.incremental;

import java.util.Random;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.peg.PegParser;
import org.pragmatica.peg.Parser;
import org.pragmatica.peg.cst.CstArray;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #51: the partial path re-parses one checkpoint subtree, which is valid only if nothing outside it
 * depended on what was inside it. Parse work that was thrown away before the checkpoint began (a failed
 * alternative, an optional or repetition that failed, either kind of predicate) may have looked at the
 * subtree's tokens, and an edit there can change its outcome. One fixture per way that can happen, each
 * compared with a fresh parse, then a seeded differential over all of them.
 */
class CheckpointDependencyTest {
    private record Edit(int offset, int length, String text) {}

    private static String shape(CstArray cst) {
        var sb = new StringBuilder();

        for (int i = 0; i < cst.nodeCount(); i++) {
            sb.append(cst.kindNameAt(i)).append(':').append(cst.parentAt(i)).append(':').append(cst.firstTokenAt(i)).append('-').append(cst.lastTokenAt(i)).append(' ');
        }

        return sb.toString();
    }

    private static void assertEditsMatchFreshParse(String grammar, String input, Set<String> checkpoints, Edit... edits) {
        var parser = PegParser.fromGrammar(grammar).unwrap();
        var ip = new IncrementalParser(parser, input, checkpoints);

        assertThat(ip.diagnostics()).as("the fixture must start clean, or the partial path is never tried").isEmpty();

        for (var edit : edits) {
            ip.edit(edit.offset(), edit.length(), edit.text());
            assertMatchesFreshParse(parser, ip);
        }
    }

    private static void assertMatchesFreshParse(Parser parser, IncrementalParser ip) {
        var fresh = parser.parse(ip.input());

        assertThat(ip.diagnostics()).as("diagnostics for '%s'", ip.input()).isEqualTo(fresh.diagnostics());
        assertThat(shape(ip.current())).as("tree for '%s'", ip.input()).isEqualTo(shape(fresh.cst()));
    }

    private static final String CHOICE_GRAMMAR = """
        File <- Item*
        Item <- Decl / Stmt
        Decl <- Name '=' Name ';'
        Stmt <- Name '=' Value ';'
        Value <- Num / Name
        Name <- [a-z]+
        Num  <- [0-9]+
        %whitespace <- [ ]+
        %parser Value
        """;

    /** An earlier alternative, a rule, failed inside the checkpoint; the edit makes it match. */
    @Test
    void failedAlternativeRule_madeToMatch() {
        assertEditsMatchFreshParse(CHOICE_GRAMMAR, "a = 1; b = 2;", Set.of("Stmt"), new Edit(4, 1, "x"));
    }

    /** The same through an inline group, so only the choice restores the position, not a rule body. */
    @Test
    void failedInlineAlternative_madeToMatch() {
        assertEditsMatchFreshParse(CHOICE_GRAMMAR.replace("Item <- Decl / Stmt", "Item <- (Name '=' Name ';') / Stmt"),
                                   "a = 1; b = 2;", Set.of("Stmt"), new Edit(4, 1, "x"));
    }

    /** An optional before the checkpoint failed inside it; the edit makes it match and move the checkpoint. */
    @Test
    void failedOptional_madeToMatch() {
        assertEditsMatchFreshParse("""
            File <- Item*
            Item <- Mark? Stmt
            Mark <- Name ':' Name ':'
            Stmt <- Name (':' Name)* '=' Num ';'
            Name <- [a-z]+
            Num  <- [0-9]+
            %whitespace <- [ ]+
            """, "a : b = 1;", Set.of("Stmt"), new Edit(5, 0, " : c"));
    }

    /** The optional inline, so only the optional restores the position, and the edit is past the first token. */
    @Test
    void failedInlineOptional_madeToMatch() {
        assertEditsMatchFreshParse("""
            File <- Item*
            Item <- (Name ':' Name ':')? Stmt
            Stmt <- Name (':' Name)* '=' Num ';'
            Name <- [a-z]+
            Num  <- [0-9]+
            %whitespace <- [ ]+
            """, "a : b = 1;", Set.of("Stmt"), new Edit(5, 0, " : c"));
    }

    /** A repetition before the checkpoint stopped inside it; the edit lets it take one more iteration. */
    @Test
    void failedRepetition_madeToMatch() {
        assertEditsMatchFreshParse("""
            File <- Item*
            Item <- Pair* Stmt
            Pair <- Name ':' Name ','
            Stmt <- Name ((':' / ',') Name)* '=' Num ';'
            Name <- [a-z]+
            Num  <- [0-9]+
            %whitespace <- [ ]+
            """, "a : b = 1;", Set.of("Stmt"), new Edit(5, 0, " , c"));
    }

    /** A negative lookahead over the checkpoint starts to match: the fresh parse is broken, not clean. */
    @Test
    void negativeLookahead_startsToMatch() {
        assertEditsMatchFreshParse(CHOICE_GRAMMAR.replace("Item <- Decl / Stmt", "Item <- !Decl Stmt"),
                                   "a = 1; b = 2;", Set.of("Stmt"), new Edit(4, 1, "x"));
    }

    /** A positive lookahead over the checkpoint stops matching. */
    @Test
    void positiveLookahead_stopsMatching() {
        assertEditsMatchFreshParse(CHOICE_GRAMMAR.replace("Item <- Decl / Stmt", "Item <- &(Name '=' Num) Stmt"),
                                   "a = 1; b = 2;", Set.of("Stmt"), new Edit(4, 1, "x"));
    }

    /** The previous item's trailing optional looked at the checkpoint's first token, and it now matches. */
    @Test
    void previousOptionalPeekedAtTheFirstToken_nowMatches() {
        assertEditsMatchFreshParse("""
            File <- Item*
            Item <- Stmt Bang?
            Bang <- '!'
            Stmt <- '!'? Name '=' Num ';'
            Name <- [a-z]+
            Num  <- [0-9]+
            %whitespace <- [ ]+
            """, "a = 1; b = 2;", Set.of("Stmt"), new Edit(7, 0, "!"));
    }

    /** A capture inside the checkpoint is read by a back-reference after it. */
    @Test
    void captureReadAfterTheCheckpoint() {
        assertEditsMatchFreshParse("""
            File <- Stmt End
            Stmt <- Num '=' $t<Name> ';'
            End <- $t '!'
            Name <- [a-z]+
            Num  <- [0-9]+
            """, "1=a;a!", Set.of("Stmt"), new Edit(2, 1, "b"));
    }

    private static final String LONG_GRAMMAR = """
        File <- Item*
        Item <- Stmt
        Stmt <- Name '=' (Long / Value) ';'
        Long <- Num ';' Name '=' Name
        Value <- Num / Name
        Name <- [a-z]+
        Num  <- [0-9]+
        %whitespace <- [ ]+
        %parser Value
        """;

    /**
     * A partial reparse whose subtree now looks past its end, into the next checkpoint. The first edit is
     * safe; the second is not, and is seen as unsafe only if the splice carried that look forward.
     */
    @Test
    void lookPastTheSubtreeEnd_introducedByAPartialReparse() {
        assertEditsMatchFreshParse(LONG_GRAMMAR, "a = x; b = 2;", Set.of("Stmt"), new Edit(4, 1, "1"), new Edit(11, 1, "y"));
    }

    private static final String BLOCK_GRAMMAR = """
        File <- Item*
        Item <- Decl / Blk
        Decl <- '{' Name '=' Name ';' Stmt* '}'
        Blk  <- '{' Stmt* '}'
        Stmt <- Name '=' Value ';'
        Value <- Num / Name
        Name <- [a-z]+
        Num  <- [0-9]+
        %whitespace <- [ ]+
        %parser Value
        """;

    /**
     * A look from above an outer checkpoint into a nested one survives a partial reparse of the outer one:
     * the first edit re-parses {@code Blk}, the second edits inside its first {@code Stmt}, where {@code Decl}
     * once failed.
     */
    @Test
    void lookIntoANestedCheckpoint_survivesAReparseOfTheOuterOne() {
        assertEditsMatchFreshParse(BLOCK_GRAMMAR, "{ a = 1; b = 2; }", Set.of("Blk", "Stmt"), new Edit(15, 0, " c = 4;"), new Edit(6, 1, "x"));
    }

    /** Nodes the splice copies keep what they recorded: an unsafe edit after a safe one elsewhere. */
    @Test
    void recordedLooks_surviveASpliceElsewhere() {
        assertEditsMatchFreshParse(BLOCK_GRAMMAR, "{ a = 1; b = 2; }", Set.of("Blk", "Stmt"), new Edit(13, 1, "3"), new Edit(6, 1, "x"));
    }

    /** A safe edit still takes the partial path, so the fix is not "always re-parse everything". */
    @Test
    void editPastEveryLook_stillTakesThePartialPath() {
        var parser = PegParser.fromGrammar(BLOCK_GRAMMAR).unwrap();
        var ip = new IncrementalParser(parser, "{ a = 1; b = 2; }", Set.of("Blk", "Stmt"));

        ip.edit(13, 1, "3");

        assertThat(ip.partialReparseCount()).isEqualTo(1);
        assertMatchesFreshParse(parser, ip);
    }

    /**
     * An edit the inner checkpoint cannot take alone is re-parsed from the enclosing one, which began before
     * the alternative that looked into the inner one, rather than from the whole file.
     */
    @Test
    void editUnsafeForTheInnerCheckpoint_isReparsedFromTheEnclosingOne() {
        var parser = PegParser.fromGrammar("""
            File <- Blk*
            Blk  <- '{' (Decl / Stmt)* '}'
            Decl <- Name '=' Name ';'
            Stmt <- Name '=' Value ';'
            Value <- Num / Name
            Name <- [a-z]+
            Num  <- [0-9]+
            %whitespace <- [ ]+
            %parser Value
            """).unwrap();
        var ip = new IncrementalParser(parser, "{ a = 1; } { b = 2; }", Set.of("Blk", "Stmt"));

        ip.edit(6, 1, "x");

        assertThat(ip.partialReparseCount()).isEqualTo(1);
        assertMatchesFreshParse(parser, ip);
        assertThat(ip.current().kindNameAt(3)).isEqualTo("Decl");
    }

    /** The repetition's iteration inline, so only the repetition restores the position. */
    @Test
    void failedInlineRepetition_madeToMatch() {
        assertEditsMatchFreshParse("""
            File <- Item*
            Item <- (Name ':' Name ',')* Stmt
            Stmt <- Name ((':' / ',') Name)* '=' Num ';'
            Name <- [a-z]+
            Num  <- [0-9]+
            %whitespace <- [ ]+
            """, "a : b = 1;", Set.of("Stmt"), new Edit(5, 0, " , c"));
    }

    /** The negative lookahead inline, so only the predicate restores the position. */
    @Test
    void inlineNegativeLookahead_startsToMatch() {
        assertEditsMatchFreshParse(CHOICE_GRAMMAR.replace("Item <- Decl / Stmt", "Item <- !(Name '=' Name ';') Stmt"),
                                   "a = 1; b = 2;", Set.of("Stmt"), new Edit(4, 1, "x"));
    }

    private static final String SUM_GRAMMAR = CHOICE_GRAMMAR.replace("Stmt <- Name '=' Value ';'", "Stmt <- Name '=' Value ('+' Value)* ';'");

    /**
     * A safe edit that adds tokens moves what later nodes recorded with them: the second edit changes the
     * token {@code Decl} failed at in the second statement, now four tokens further on.
     */
    @Test
    void recordedLooks_moveWithTheTokens() {
        assertEditsMatchFreshParse(SUM_GRAMMAR, "a = 1; b = 2;", Set.of("Stmt"), new Edit(5, 0, " + 3"), new Edit(15, 1, "x"));
    }

    /** What the new subtree looked at past its end raises the nodes after it, not the ones before. */
    @Test
    void lookPastTheSubtree_doesNotRaiseTheNodesBeforeIt() {
        var parser = PegParser.fromGrammar(SUM_GRAMMAR).unwrap();
        var ip = new IncrementalParser(parser, "a = 1; b = 2;", Set.of("Stmt"));

        ip.edit(12, 0, " + 3");
        assertMatchesFreshParse(parser, ip);
        ip.edit(5, 0, " + 4");
        assertMatchesFreshParse(parser, ip);

        assertThat(ip.partialReparseCount()).isEqualTo(2);
    }

    /**
     * A char-level class reads a token's text, not only its kind: {@code z} to {@code b} keeps the token's
     * kind and span, and still makes {@code Decl} match.
     */
    @Test
    void sameKindDifferentText_isAChange() {
        assertEditsMatchFreshParse(CHOICE_GRAMMAR.replace("Decl <- Name '=' Name ';'", "Decl <- Name '=' [a-m] ';'"),
                                   "a = z; b = 2;", Set.of("Stmt"), new Edit(4, 1, "b"));
    }

    /**
     * A memoised subtree is replayed after work thrown away at its own position looked into it: {@code !Pre}
     * runs between the first parse of {@code Item} and its replay. Found by an independent verifier.
     */
    @Test
    void memoReplay_afterALookaheadIntoTheSubtree() {
        assertEditsMatchFreshParse("""
            File <- Stmt+
            Stmt <- Item '#' / !Pre Item ';' / Wild ';'
            Pre  <- Name '+' '>'
            Wild <- Name Op Op
            Item <- Name Op Op?
            Op   <- '+' / '-' / '>'
            Name <- [a-z]+
            %whitespace <- [ ]+
            %memo Item
            """, "a + - ;", Set.of("Item"), new Edit(4, 1, ">"));
    }

    /** The same through an optional: after the edit the fresh parse is broken. */
    @Test
    void memoReplay_afterAnOptionalIntoTheSubtree() {
        assertEditsMatchFreshParse("""
            File <- Stmt+
            Stmt <- Item '#' / Pre? Item ';'
            Pre  <- Name '+' '>' Name
            Item <- Name Op Op? Name?
            Op   <- '+' / '-' / '>'
            Name <- [a-z]+
            %memo Item
            """, "a->a;", Set.of("Item"), new Edit(1, 1, "+"));
    }

    /**
     * Committed work looks at the token after it without backtracking when a guard holds: {@code !'='} in
     * {@code LShift} succeeds and records nothing. That token is the checkpoint's first, so an edit changing it
     * is never safe for that checkpoint. Found in review (CodeRabbit, PR #53).
     */
    @Test
    void guardThatHolds_lookedAtTheFirstToken() {
        assertEditsMatchFreshParse("""
            File   <- LShift Outer
            LShift <- '<' '<' !'='
            Outer  <- '='? Inner ';'
            Inner  <- Name
            Name   <- [a-z]+
            %parser Outer
            %parser Inner
            """, "<<x;", Set.of("Outer", "Inner"), new Edit(2, 0, "="));
    }

    /**
     * A zero-width checkpoint ends before the node after it begins, at the same token. What the new subtree
     * looked at must still raise that node: "after" is parse order, not token order. Found in review
     * (CodeRabbit, PR #53).
     */
    @Test
    void zeroWidthCheckpoint_raisesTheNodeAfterItAtTheSameToken() {
        assertEditsMatchFreshParse("""
            File <- Probe Stmt
            Probe <- &('a' / ('b' '=' Num ';'))
            Stmt <- ('a' / 'b') '=' Value ';'
            Value <- Num / Name
            Name <- [a-z]+
            Num <- [0-9]+
            %parser Probe
            %parser Stmt
            %parser Value
            """, "a=1;", Set.of("Probe", "Stmt"), new Edit(0, 1, "b"), new Edit(2, 1, "x"));
    }

    private static final String MEMO_GRAMMAR = """
        File <- Item*
        Item <- Stmt '!' / Stmt ';'
        Stmt <- Name '=' (Decl / Value)
        Decl <- Name '=' Name
        Value <- Num / Name
        Name <- [a-z]+
        Num  <- [0-9]+
        %whitespace <- [ ]+
        %parser Value
        %memo Stmt
        """;

    private static final String[][] FUZZ = {
        {CHOICE_GRAMMAR, "a = 1; b = c; d = 2;", "Stmt"},
        {CHOICE_GRAMMAR.replace("Item <- Decl / Stmt", "Item <- !Decl Stmt / Decl"), "a = 1; b = c; d = 2;", "Stmt"},
        {CHOICE_GRAMMAR.replace("Item <- Decl / Stmt", "Item <- &(Name '=' Num) Stmt / Decl"), "a = 1; b = 2; d = 2;", "Stmt"},
        {LONG_GRAMMAR, "a = x; b = 2; c = 3;", "Stmt"},
        {BLOCK_GRAMMAR, "{ a = 1; b = 2; } { c = d; }", "Blk,Stmt"},
        {MEMO_GRAMMAR, "a = 1; b = c = d; e = f!", "Stmt,Item"},
    };
    private static final String[] PIECES = {"a", "b", "1", "22", "=", ";", " ", "!", "{", "}", "", "", "x = 1;", "c = d"};

    @Test
    void seededEdits_matchAFreshParse() {
        int partial = 0;

        for (var fixture : FUZZ) {
            var parser = PegParser.fromGrammar(fixture[0]).unwrap();
            var checkpoints = Set.of(fixture[2].split(","));

            for (int seed = 0; seed < 300; seed++) {
                var random = new Random(seed);
                var ip = new IncrementalParser(parser, fixture[1], checkpoints);

                for (int step = 0; step < 10; step++) {
                    var before = ip.input();
                    int offset = random.nextInt(before.length() + 1);
                    int length = Math.min(random.nextInt(3), before.length() - offset);
                    int count = ip.partialReparseCount();

                    ip.edit(offset, length, PIECES[random.nextInt(PIECES.length)]);

                    if (ip.partialReparseCount() > count) {
                        partial++;
                    }

                    var fresh = parser.parse(ip.input());

                    assertThat(shape(ip.current())).as("seed %d step %d: '%s' -> '%s'", seed, step, before, ip.input())
                                                   .isEqualTo(shape(fresh.cst()));
                    assertThat(ip.diagnostics()).as("seed %d step %d: '%s'", seed, step, ip.input())
                                                .isEqualTo(fresh.diagnostics());
                }
            }
        }

        // 202 of 18,000 edits took the partial path when this was written: these grammars are built so that
        // thrown-away work looks into almost every checkpoint, which is exactly when it must be refused.
        assertThat(partial).as("the partial path must be exercised, or this test compares nothing").isGreaterThan(150);
    }
}
