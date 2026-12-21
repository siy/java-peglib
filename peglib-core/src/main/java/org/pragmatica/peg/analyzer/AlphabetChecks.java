package org.pragmatica.peg.analyzer;

import java.util.ArrayList;
import java.util.List;

import org.pragmatica.peg.generator.ParserGenerator;
import org.pragmatica.peg.grammar.Expression;
import org.pragmatica.peg.grammar.Grammar;
import org.pragmatica.peg.lexer.Dfa;
import org.pragmatica.peg.lexer.DfaBuilder;


/**
 * Issue #55 — report characters above U+00FF that the lexer cannot honour one by one.
 *
 * <p>The DFA alphabet is 0..255 plus a single transition shared by every character above it. A
 * literal naming such a character cannot be compiled at all, so it is an error. A character class
 * listing one compiles, but not as written: a positive class drops the member, and a negated class
 * still accepts it along with every other character above U+00FF. Those are warnings, because the
 * grammar keeps working exactly as it did before the check existed.
 *
 * <p>This check deliberately does not build the DFA: a literal of this kind makes the build fail,
 * so a check that needed the DFA would report nothing in exactly the case it exists for.
 */
final class AlphabetChecks {
    private AlphabetChecks() {}

    static List<Finding> check(Grammar grammar) {
        var findings = new ArrayList<Finding>();

        grammar.rules()
               .forEach(rule -> visit(rule.name(),
                                      rule.expression(),
                                      findings));
        grammar.whitespace()
               .onPresent(ws -> visit("%whitespace", ws, findings));

        return List.copyOf(findings);
    }

    private static void visit(String ruleName, Expression expr, List<Finding> findings) {
        switch (expr) {
            case Expression.Literal lit -> checkLiteral(ruleName, lit, findings);
            case Expression.CharClass cc -> checkClass(ruleName, cc, findings);
            case Expression.Sequence seq -> seq.elements()
                                               .forEach(e -> visit(ruleName, e, findings));
            case Expression.Choice choice -> choice.alternatives()
                                                   .forEach(e -> visit(ruleName, e, findings));
            case Expression.ZeroOrMore zom -> visit(ruleName, zom.expression(), findings);
            case Expression.OneOrMore oom -> visit(ruleName, oom.expression(), findings);
            case Expression.Optional opt -> visit(ruleName, opt.expression(), findings);
            case Expression.Repetition rep -> visit(ruleName, rep.expression(), findings);
            case Expression.And and -> visit(ruleName, and.expression(), findings);
            case Expression.Not not -> visit(ruleName, not.expression(), findings);
            case Expression.TokenBoundary tb -> visit(ruleName, tb.expression(), findings);
            case Expression.Ignore ig -> visit(ruleName, ig.expression(), findings);
            case Expression.Capture cap -> visit(ruleName, cap.expression(), findings);
            case Expression.CaptureScope cs -> visit(ruleName, cs.expression(), findings);
            case Expression.Group grp -> visit(ruleName, grp.expression(), findings);
            default -> {}
        }
    }

    private static void checkLiteral(String ruleName, Expression.Literal lit, List<Finding> findings) {
        int outside = DfaBuilder.firstOutsideAlphabet(lit.text());

        if (outside < 0) {
            return;
        }

        findings.add(Finding.error("grammar.literal-outside-alphabet",
                                   ruleName,
                                   "literal '" + lit.text()
                                  + "' in rule '" + ruleName
                                  + "' cannot be lexed: " + DfaBuilder.describeOutsideAlphabet(lit.text(), outside))
                            .atLine(lit.span()
                                       .start()
                                       .line()));
    }

    private static void checkClass(String ruleName, Expression.CharClass cc, List<Finding> findings) {
        if (!listsCharAboveAlphabet(cc)) {
            return;
        }

        var effect = cc.negated()
                     ? "still matches the characters above U+00FF it lists: a negated class accepts every character"
                       + " above U+00FF"
                     : "never matches the characters above U+00FF it lists: the lexer drops them";

        findings.add(Finding.warning("grammar.char-class-outside-alphabet",
                                     ruleName,
                                     "character class in rule '" + ruleName + "' " + effect)
                            .atLine(cc.span()
                                      .start()
                                      .line()));
    }

    private static boolean listsCharAboveAlphabet(Expression.CharClass cc) {
        for (var range : ParserGenerator.charClassRanges(cc.pattern(), cc.caseInsensitive())) {
            if (range[1] >= Dfa.ALPHABET_SIZE) {
                return true;
            }
        }

        return false;
    }
}
