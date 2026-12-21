package org.pragmatica.peg.analyzer;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.pragmatica.lang.Option;
import org.pragmatica.peg.generator.ParserGenerator;
import org.pragmatica.peg.grammar.Expression;
import org.pragmatica.peg.grammar.Grammar;
import org.pragmatica.peg.grammar.Rule;
import org.pragmatica.peg.lexer.Dfa;
import org.pragmatica.peg.lexer.DfaBuilder;
import org.pragmatica.peg.lexer.RuleClassifier;
import org.pragmatica.peg.lexer.RuleKind;


/**
 * Issue #56 — report a one-character lexer rule whose class lists characters another token takes.
 *
 * <p>Inline literals outrank lexer rules, so {@code Punct <- [.,;]} never produces {@code .} once a
 * parser rule spells {@code '.'}: that character lexes as the literal's kind, and a rule that
 * expects {@code Punct} there stops. {@code grammar.unreachable-kind} stays silent because
 * {@code Punct} still wins for {@code ,} and {@code ;}. The verdict is read from the DFA itself,
 * one character at a time, so it is whatever the lexer actually does.
 *
 * <p>Only a body that is one positive class counts. A negated class ({@code [^\n]}) is usually a
 * deliberate catch-all whose whole point is to lose to every other token, and a multi-character
 * rule ({@code [a-z]+} against keyword literals) is the ordinary keyword case.
 */
final class ShadowedClassChecks {
    private ShadowedClassChecks() {}

    static List<Finding> check(Grammar grammar) {
        return RuleClassifier.classify(grammar)
                             .flatMap(classification -> DfaBuilder.build(grammar, classification)
                                                                  .map(built -> run(grammar,
                                                                                    classification,
                                                                                    built)))
                             .or(List::of);
    }

    private static List<Finding> run(Grammar grammar,
                                     RuleClassifier.Classification classification,
                                     DfaBuilder.Built built) {
        var owners = kindOwners(built.kinds());
        var findings = new ArrayList<Finding>();

        for (var rule : grammar.rules()) {
            var kind = built.kinds()
                            .ruleNameToKind()
                            .get(rule.name());

            if (kind == null || classification.kinds()
                                              .get(rule.name()) != RuleKind.LEXER) {
                continue;
            }

            singlePositiveClass(rule.expression()).onPresent(cc -> checkClass(rule,
                                                                               cc,
                                                                               kind,
                                                                               built,
                                                                               owners,
                                                                               findings));
        }

        return List.copyOf(findings);
    }

    private static void checkClass(Rule rule,
                                   Expression.CharClass cc,
                                   int kind,
                                   DfaBuilder.Built built,
                                   Map<Integer, String> owners,
                                   List<Finding> findings) {
        var takenBy = new LinkedHashMap<Integer, StringBuilder>();
        boolean producesAny = false;

        for (var range : ParserGenerator.charClassRanges(cc.pattern(), cc.caseInsensitive())) {
            for (int c = range[0]; c <= Math.min(range[1], Dfa.ALPHABET_SIZE - 1); c++) {
                int winner = winnerFor(c, built);

                if (winner == kind) {
                    producesAny = true;
                } else if (winner != Dfa.NO_ACCEPT) {
                    var chars = takenBy.computeIfAbsent(winner, _ -> new StringBuilder());

                    chars.append(chars.isEmpty()
                                 ? ""
                                 : " ")
                         .append(show(c));
                }
            }
        }
        // A rule that wins for nothing is grammar.unreachable-kind's finding, not this one.
        if (!producesAny || takenBy.isEmpty()) {
            return;
        }

        var detail = new StringBuilder();

        takenBy.forEach((winner, chars) -> detail.append(detail.isEmpty()
                                                         ? ""
                                                         : "; ")
                                                 .append(chars)
                                                 .append(" lex as ")
                                                 .append(owners.get(winner)));
        findings.add(Finding.warning("grammar.char-class-shadowed",
                                     rule.name(),
                                     "lexer rule '" + rule.name()
                                    + "' lists characters it never produces: " + detail
                                    + ". A rule that should accept them must name that token as well")
                            .atLine(cc.span()
                                      .start()
                                      .line()));
    }

    /** The kind the lexer emits for the one-character input {@code c}. */
    private static int winnerFor(int c, DfaBuilder.Built built) {
        int state = built.dfa()
                         .transition(Dfa.START_STATE, c);

        if (state == Dfa.NO_TRANSITION) {
            return Dfa.NO_ACCEPT;
        }

        int accepted = built.dfa()
                            .acceptKind(state);
        var resolution = built.kinds()
                              .keywordResolutions()
                              .get(accepted);

        return resolution == null
               ? accepted
               : resolution.textToKind()
                           .getOrDefault(String.valueOf((char) c), accepted);
    }

    private static Option<Expression.CharClass> singlePositiveClass(Expression expr) {
        return switch (expr) {
            case Expression.CharClass cc when !cc.negated() -> Option.some(cc);
            case Expression.TokenBoundary tb -> singlePositiveClass(tb.expression());
            case Expression.Group grp -> singlePositiveClass(grp.expression());
            case Expression.Ignore ig -> singlePositiveClass(ig.expression());
            default -> Option.none();
        };
    }

    private static Map<Integer, String> kindOwners(DfaBuilder.TokenKindAssignment kinds) {
        var owners = new HashMap<Integer, String>();
        var names = kinds.kindNameTable();

        for (int kind = 0; kind < names.length; kind++) {
            owners.put(kind, "token kind " + names[kind]);
        }
        kinds.inlineLiteralToKind()
             .forEach((key, kind) -> owners.put(kind, "literal '" + DfaBuilder.inlineLiteralText(key) + "'"));
        kinds.ruleNameToKind()
             .forEach((name, kind) -> owners.put(kind, "rule '" + name + "'"));

        return owners;
    }

    private static String show(int c) {
        return c > ' ' && c < 127
               ? "'" + (char) c + "'"
               : String.format("'\\x%02x'", c);
    }
}
