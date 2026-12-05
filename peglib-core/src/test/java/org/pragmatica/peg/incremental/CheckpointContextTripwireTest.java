package org.pragmatica.peg.incremental;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.pragmatica.peg.PegParser;
import org.pragmatica.peg.cst.CstArray;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Issue #51: a choice above a checkpoint can depend on the checkpoint's content. Editing {@code 1} to
 * {@code x} inside {@code Stmt} makes the earlier alternative {@code Decl} match, which only a parse
 * from above the checkpoint can see.
 */
class CheckpointContextTripwireTest {
    private static final String GRAMMAR = """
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

    private static String kinds(CstArray cst) {
        var sb = new StringBuilder();

        for (int i = 0; i < cst.nodeCount(); i++) {
            sb.append(cst.kindNameAt(i)).append(' ');
        }

        return sb.toString().trim();
    }

    @Test
    void earlierAlternativeMadeToMatch_matchesAFreshParse() {
        var parser = PegParser.fromGrammar(GRAMMAR).unwrap();
        var ip = new IncrementalParser(parser, "a = 1; b = 2;", Set.of("Stmt"));

        ip.edit(4, 1, "x");

        assertThat(kinds(ip.current())).isEqualTo(kinds(parser.parse(ip.input()).cst()));
    }
}
