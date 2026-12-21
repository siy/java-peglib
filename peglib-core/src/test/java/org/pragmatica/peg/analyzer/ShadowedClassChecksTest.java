package org.pragmatica.peg.analyzer;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.pragmatica.peg.PegParser;
import org.pragmatica.peg.analyzer.Finding.Severity;
import org.pragmatica.peg.grammar.GrammarParser;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #56 — a one-character lexer rule whose class lists characters another token takes. Each
 * finding is paired with the parse or lex that shows it is true.
 */
class ShadowedClassChecksTest {
    private static final String TAG = "grammar.char-class-shadowed";
    private static final String ISSUE_56 = "Doc <- Text Path?\nText <- (Word / Punct)*\nPath <- Word ('.' Word)*\n"
                                         + "Word <- < [a-z]+ >\nPunct <- [.,;]\n%whitespace <- [ ]*\n";

    private static List<Finding> findings(String grammar) {
        return Analyzer.analyze(GrammarParser.parse(grammar).unwrap())
                       .findings()
                       .stream()
                       .filter(f -> TAG.equals(f.tag()))
                       .toList();
    }

    private static boolean accepts(String grammar, String input) {
        return PegParser.fromGrammar(grammar)
                        .unwrap()
                        .parse(input)
                        .isSuccess();
    }

    @Test
    void classPartlyTakenByAnInlineLiteral_isReported_namingTheCharAndTheLiteral() {
        assertThat(accepts(ISSUE_56, "a , b ; c")).isTrue();
        assertThat(accepts(ISSUE_56, "a . b , c")).isFalse();
        assertThat(findings(ISSUE_56)).singleElement()
                                      .satisfies(f -> {
                                          assertThat(f.severity()).isEqualTo(Severity.WARNING);
                                          assertThat(f.ruleName()).isEqualTo("Punct");
                                          assertThat(f.line()).isEqualTo(5);
                                          assertThat(f.message()).contains("'.' lex as literal '.'")
                                                                 .doesNotContain("','")
                                                                 .doesNotContain("';'");
                                      });
    }

    @Test
    void classPartlyTakenByAnEarlierLexerRule_isReported_namingTheRule() {
        var grammar = "Doc <- (Word / Dot / Punct)*\nWord <- < [a-z]+ >\nDot <- '.'\nPunct <- [.,]\n"
                    + "%whitespace <- [ ]*\n";

        assertThat(findings(grammar)).singleElement()
                                     .satisfies(f -> assertThat(f.message()).contains("'.' lex as rule 'Dot'"));
    }

    @Test
    void severalCharsTakenBySeveralTokens_areAllNamed() {
        var grammar = "Doc <- Text (':' Path)?\nText <- (Word / Punct)*\nPath <- Word ('.' Word)*\n"
                    + "Word <- < [a-z]+ >\nPunct <- [.,:;]\n%whitespace <- [ ]*\n";

        assertThat(findings(grammar)).singleElement()
                                     .satisfies(f -> assertThat(f.message()).contains("':' lex as literal ':'")
                                                                            .contains("'.' lex as literal '.'"));
    }

    @Test
    void namedTokensForEveryChar_isTheFix_andIsNotReported() {
        var grammar = "Doc <- Text Path?\nText <- (Word / Dot / Punct)*\nPath <- Word (Dot Word)*\n"
                    + "Word <- < [a-z]+ >\nDot <- '.'\nPunct <- [,;]\n%whitespace <- [ ]*\n";

        assertThat(accepts(grammar, "a . b , c")).isTrue();
        assertThat(findings(grammar)).isEmpty();
    }

    /** A negated class is a catch-all that is meant to lose to every other token. */
    @Test
    void negatedCatchAll_isNotReported() {
        var grammar = "Doc <- (Word / '.' / Any)*\nWord <- < [a-z]+ >\nAny <- [^\\n]\n%whitespace <- [ ]*\n";

        assertThat(findings(grammar)).isEmpty();
    }

    /** Wholly taken is grammar.unreachable-kind's finding; reporting it twice would be noise. */
    @Test
    void classTakenEntirely_isLeftToUnreachableKind() {
        var grammar = "Doc <- (Word / Punct / '.')*\nWord <- < [a-z]+ >\nPunct <- [.]\n%whitespace <- [ ]*\n";

        assertThat(findings(grammar)).isEmpty();
    }

    @Test
    void java25_hasNoSuchFinding() throws Exception {
        assertThat(findings(Files.readString(Path.of("src/test/resources/java25.peg")))).isEmpty();
    }
}
