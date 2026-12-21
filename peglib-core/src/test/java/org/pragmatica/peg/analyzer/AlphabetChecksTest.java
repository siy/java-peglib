package org.pragmatica.peg.analyzer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.peg.PegParser;
import org.pragmatica.peg.analyzer.Finding.Severity;
import org.pragmatica.peg.grammar.GrammarParser;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #55 — characters above U+00FF. Compilation must refuse a literal it cannot lex instead of
 * throwing, and the analyzer must say what a class listing such a character really does. Each
 * class finding is paired with the lex that shows it is true.
 */
class AlphabetChecksTest {
    private static final Set<String> TAGS = Set.of("grammar.literal-outside-alphabet",
                                                   "grammar.char-class-outside-alphabet");
    private static final String WORDS = "A <- < [a-z]+ >\n%whitespace <- [ ]*\n";

    private static List<Finding> findings(String grammar) {
        return Analyzer.analyze(GrammarParser.parse(grammar).unwrap())
                       .findings()
                       .stream()
                       .filter(f -> TAGS.contains(f.tag()))
                       .toList();
    }

    private static String refusal(String grammar) {
        return PegParser.fromGrammar(grammar)
                        .fold(cause -> cause.message(), _ -> "compiled");
    }

    private static String firstKind(String grammar, String input) {
        var tokens = PegParser.fromGrammar(grammar)
                              .unwrap()
                              .lex(input);

        return tokens.kindName(0);
    }

    @Test
    void inlineLiteralAboveU00FF_isRefused_notThrown() {
        var grammar = "S <- A '≤' A\n" + WORDS;

        assertThat(refusal(grammar)).contains("'≤'")
                                    .contains("U+2264");
    }

    @Test
    void lexerRuleLiteralAboveU00FF_isRefusedWhenReferenced() {
        var grammar = "S <- A Le A\nLe <- < '≤' [0-9]? >\n" + WORDS;

        assertThat(refusal(grammar)).contains("Le")
                                    .contains("U+2264");
    }

    @Test
    void delimitedBlockWithDelimitersAboveU00FF_isRefusedWhenReferenced() {
        var grammar = "S <- A Quote\nQuote <- '‹' (!'›' .)* '›'\n" + WORDS;

        assertThat(refusal(grammar)).contains("Quote")
                                    .contains("U+2039");
    }

    @Test
    void unreferencedLexerRuleWithSuchALiteral_isSkipped_andTheRestCompiles() {
        var grammar = "S <- A+\nX <- < 'a≤' [0-9] >\n" + WORDS;

        assertThat(PegParser.fromGrammar(grammar)
                            .unwrap()
                            .parse("ab cd")
                            .isSuccess()).isTrue();
        assertThat(findings(grammar)).singleElement()
                                     .satisfies(f -> {
                                         assertThat(f.tag()).isEqualTo("grammar.literal-outside-alphabet");
                                         assertThat(f.severity()).isEqualTo(Severity.ERROR);
                                         assertThat(f.ruleName()).isEqualTo("X");
                                         assertThat(f.line()).isEqualTo(2);
                                     });
    }

    /** The boundary: U+00FF is inside the alphabet, U+0100 is the first character outside it. */
    @Test
    void literalUpToU00FF_compilesAndMatches_andU0100IsRefused() {
        assertThat(PegParser.fromGrammar("S <- 'ÿ' A\n" + WORDS)
                            .unwrap()
                            .parse("ÿ ab")
                            .isSuccess()).isTrue();
        assertThat(findings("S <- 'ÿ' A\n" + WORDS)).isEmpty();
        assertThat(refusal("S <- 'Ā' A\n" + WORDS)).contains("U+0100");
    }

    @Test
    void literalAboveU00FF_isAnAnalyzerError_withTheRuleAndLine() {
        var grammar = "S <- A Op A\nOp <- '<' / '≤'\n%parser Op\n" + WORDS;

        assertThat(findings(grammar)).singleElement()
                                     .satisfies(f -> {
                                         assertThat(f.tag()).isEqualTo("grammar.literal-outside-alphabet");
                                         assertThat(f.severity()).isEqualTo(Severity.ERROR);
                                         assertThat(f.ruleName()).isEqualTo("Op");
                                         assertThat(f.line()).isEqualTo(2);
                                         assertThat(f.message()).contains("U+2264");
                                     });
    }

    @Test
    void positiveClassListingU2264_neverProducesIt_isAWarning() {
        var grammar = "S <- (X / W)*\nX <- < [≤!] >\nW <- < [a-z]+ >\n%whitespace <- [ ]*\n";

        assertThat(firstKind(grammar, "!")).isEqualTo("X");
        assertThat(firstKind(grammar, "≤")).isNotEqualTo("X");
        assertThat(findings(grammar)).singleElement()
                                     .satisfies(f -> {
                                         assertThat(f.tag()).isEqualTo("grammar.char-class-outside-alphabet");
                                         assertThat(f.severity()).isEqualTo(Severity.WARNING);
                                         assertThat(f.ruleName()).isEqualTo("X");
                                         assertThat(f.line()).isEqualTo(2);
                                         assertThat(f.message()).contains("never matches");
                                     });
    }

    @Test
    void negatedClassListingU2264_stillMatchesIt_isAWarning() {
        var grammar = "S <- X*\nX <- < [^≤ ] >\n%whitespace <- [ ]*\n";

        assertThat(firstKind(grammar, "≤")).isEqualTo("X");
        assertThat(findings(grammar)).singleElement()
                                     .satisfies(f -> {
                                         assertThat(f.tag()).isEqualTo("grammar.char-class-outside-alphabet");
                                         assertThat(f.severity()).isEqualTo(Severity.WARNING);
                                         assertThat(f.message()).contains("still matches");
                                     });
    }

    @Test
    void classWithinTheAlphabet_isNotReported() {
        assertThat(findings("S <- X*\nX <- < [^a\\xff] >\nY <- < [\\x00-\\xff] >\n%whitespace <- [ ]*\n")).isEmpty();
    }

    @Test
    void java25_hasNoSuchFinding() throws Exception {
        assertThat(findings(Files.readString(Path.of("src/test/resources/java25.peg")))).isEmpty();
    }
}
