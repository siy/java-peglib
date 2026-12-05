package org.pragmatica.peg.grammar;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.peg.error.ParseError;
import org.pragmatica.peg.grammar.analysis.LeftRecursionAnalysis;
import org.pragmatica.peg.source.SourceLocation;


/**
 * A complete PEG grammar — collection of rules with directives.
 *
 * <p>{@code suggestRules} is the list of rule names declared at grammar level via
 * {@code %suggest RuleName}. The literal alternatives of those rules form a
 * suggestion vocabulary used by error reporting to emit "did you mean 'X'?"
 * hints on near-miss identifier failures. When empty, no suggestion logic is
 * activated and hot paths remain unaffected.
 *
 * <p>{@code imports} (0.2.8) is the list of {@code %import} directives declared
 * at grammar level. When empty the grammar is standalone; when non-empty it must
 * be passed through {@link GrammarResolver} before being handed to the engine
 * or generator. After resolution the composed {@code Grammar} carries an empty
 * {@code imports} list and all imported rules appear as regular entries in
 * {@link #rules()}.
 *
 * <p>{@code checkpointRules} (0.6.1) is the set of rule names declared at grammar
 * level via {@code %checkpoint RuleName}. These designate incremental-reparse
 * boundaries consumed by {@code IncrementalParser}. Unknown rule names are
 * accepted without validation (silently ignored by the engine) — matches the
 * relaxed-directive principle used for {@code %recover}.
 *
 * <p>{@code memoRules} (0.7.1) is the set of rule names declared at grammar level
 * via {@code %memo RuleName}. These designate rules whose successful parse the
 * generated parser memoises at a token position, so grammar shapes that re-parse
 * the same substructure through different enclosing rules (Java's JLS 14.8
 * statement-expression restriction) replay the subtree instead of re-parsing it.
 * Purely an optimisation — replay is semantics-preserving, and the generator
 * ignores the directive entirely for grammars using named captures. Unknown rule
 * names are accepted without validation, matching {@code checkpointRules}.
 *
 * <h2>Construction (parse-don't-validate)</h2>
 *
 * <p>Use {@link #grammar(List, Option, Option, Option, List, List)} to build a
 * {@code Grammar} — the factory runs the same checks formerly performed by
 * {@code validate()} (undefined rule references, unsupported indirect
 * left-recursion) and returns {@link Result.Failure} when those fail.
 *
 * <p>The record's canonical constructor remains technically callable (Java
 * records require canonical-ctor visibility ≥ class visibility), but it is for
 * internal/library use only — external callers should always go through
 * {@link #grammar(List, Option, Option, Option, List, List)}. Constructing a
 * {@code Grammar} via {@code new} bypasses validation and the resulting object
 * may be rejected by the engine and generator at use time.
 *
 * @since 0.4.0 — parse-don't-validate factory replaces the post-construction
 * {@code validate()} method.
 */
public record Grammar(List<Rule> rules,
                      Option<String> startRule,
                      Option<Expression> whitespace,
                      Option<Expression> word,
                      List<String> suggestRules,
                      List<Import> imports,
                      Map<String, Set<Character>> recoverSets,
                      Set<String> checkpointRules,
                      Set<String> memoRules,
                      Set<String> parserRules,
                      List<NestingPair> nestingTrivia) {
    /**
     * Canonical compact constructor. Defensively copies every collection component so the
     * record is immutable regardless of how callers construct it.
     *
     * @since 0.6.1
     */
    public Grammar {
        // Every collection component is copied. A Grammar ends up inside a Parser that
        // PegParser publishes into a process-wide cache and hands to arbitrary threads, so the
        // whole safety argument rests on it being genuinely immutable after construction —
        // that must not depend on every producer remembering to pre-copy.
        rules = List.copyOf(rules);
        suggestRules = List.copyOf(suggestRules);
        imports = List.copyOf(imports);
        recoverSets = Map.copyOf(recoverSets);
        checkpointRules = Set.copyOf(checkpointRules);
        memoRules = Set.copyOf(memoRules);
        parserRules = Set.copyOf(parserRules);
        nestingTrivia = List.copyOf(nestingTrivia);
    }

    /**
     * Backwards-compatible canonical-shaped factory. Defaults
     * {@code recoverSets} and {@code checkpointRules} to empty.
     *
     * @since 0.4.0
     */
    public static Result<Grammar> grammar(List<Rule> rules,
                                          Option<String> startRule,
                                          Option<Expression> whitespace,
                                          Option<Expression> word,
                                          List<String> suggestRules,
                                          List<Import> imports) {
        return grammar(rules, startRule, whitespace, word, suggestRules, imports, Map.of(), Set.of());
    }

    /**
     * Backwards-compatible 7-arg factory. Defaults
     * {@code checkpointRules} to the empty set.
     *
     * @since 0.6.0
     */
    public static Result<Grammar> grammar(List<Rule> rules,
                                          Option<String> startRule,
                                          Option<Expression> whitespace,
                                          Option<Expression> word,
                                          List<String> suggestRules,
                                          List<Import> imports,
                                          Map<String, Set<Character>> recoverSets) {
        return grammar(rules, startRule, whitespace, word, suggestRules, imports, recoverSets, Set.of());
    }

    /**
     * Construct a validated {@code Grammar}.
     *
     * <p>Runs the legacy {@code validate()} checks during construction:
     * <ul>
     *   <li>every {@link Expression.Reference} must point to a rule defined in
     *       {@code rules};</li>
     *   <li>the rule reference graph contains no <b>indirect</b> left-recursion
     *       cycles (cycle length &gt; 1). Direct left-recursion is supported via
     *       Warth-style seeding and is allowed.</li>
     * </ul>
     *
     * <p>{@code checkpointRules} is NOT validated — unknown rule names are
     * accepted and silently ignored by the incremental engine. This matches
     * the relaxed-directive principle already applied to {@code recoverSets}.
     *
     * <p>On failure, returns a {@link Result.Failure} carrying a
     * {@link ParseError.SemanticError} describing the offending rule.
     *
     * @since 0.6.1 — accepts grammar-level {@code checkpointRules} populated
     * from {@code %checkpoint RuleName} directives.
     */
    public static Result<Grammar> grammar(List<Rule> rules,
                                          Option<String> startRule,
                                          Option<Expression> whitespace,
                                          Option<Expression> word,
                                          List<String> suggestRules,
                                          List<Import> imports,
                                          Map<String, Set<Character>> recoverSets,
                                          Set<String> checkpointRules) {
        return grammar(rules, startRule, whitespace, word, suggestRules, imports, recoverSets, checkpointRules, Set.of());
    }

    /**
     * Full factory.
     *
     * <p>{@code memoRules} is NOT validated — unknown rule names are accepted
     * and silently ignored by the generator, matching {@code checkpointRules}.
     *
     * @since 0.7.1 — accepts grammar-level {@code memoRules} populated from
     * {@code %memo RuleName} directives.
     */
    public static Result<Grammar> grammar(List<Rule> rules,
                                          Option<String> startRule,
                                          Option<Expression> whitespace,
                                          Option<Expression> word,
                                          List<String> suggestRules,
                                          List<Import> imports,
                                          Map<String, Set<Character>> recoverSets,
                                          Set<String> checkpointRules,
                                          Set<String> memoRules) {
        return grammar(rules,
                       startRule,
                       whitespace,
                       word,
                       suggestRules,
                       imports,
                       recoverSets,
                       checkpointRules,
                       memoRules,
                       Set.of());
    }

    /**
     * @since 0.7.2 — accepts grammar-level {@code parserRules} populated from
     * {@code %parser RuleName} directives, which pin a rule to PARSER classification.
     *
     * <p>Like {@code memoRules}, these are NOT validated here: a pin naming a rule the grammar
     * does not declare is inert rather than fatal, so a grammar stays usable while it is being
     * edited.
     */
    public static Result<Grammar> grammar(List<Rule> rules,
                                          Option<String> startRule,
                                          Option<Expression> whitespace,
                                          Option<Expression> word,
                                          List<String> suggestRules,
                                          List<Import> imports,
                                          Map<String, Set<Character>> recoverSets,
                                          Set<String> checkpointRules,
                                          Set<String> memoRules,
                                          Set<String> parserRules) {
        return grammar(rules,
                       startRule,
                       whitespace,
                       word,
                       suggestRules,
                       imports,
                       recoverSets,
                       checkpointRules,
                       memoRules,
                       parserRules,
                       List.of());
    }

    /**
     * @since 0.7.3 — accepts grammar-level {@code nestingTrivia} populated from
     * {@code %nest '<open>' '<close>'} directives, each declaring one delimiter pair whose
     * occurrences nest and which is therefore lexed by a depth-counting scanner rather than a
     * DFA path.
     *
     * <p>Unlike the rule-name directives above, these ARE validated — by
     * {@link GrammarParser}, which refuses an empty delimiter at parse time. An empty open
     * delimiter would advance the scanner by zero characters and hang the lexer, so it is the
     * one directive argument for which the relaxed "unknown names are inert" policy would be
     * actively unsafe.
     */
    public static Result<Grammar> grammar(List<Rule> rules,
                                          Option<String> startRule,
                                          Option<Expression> whitespace,
                                          Option<Expression> word,
                                          List<String> suggestRules,
                                          List<Import> imports,
                                          Map<String, Set<Character>> recoverSets,
                                          Set<String> checkpointRules,
                                          Set<String> memoRules,
                                          Set<String> parserRules,
                                          List<NestingPair> nestingTrivia) {
        return validate(new Grammar(rules,
                                    startRule,
                                    whitespace,
                                    word,
                                    suggestRules,
                                    imports,
                                    recoverSets,
                                    checkpointRules,
                                    memoRules,
                                    parserRules,
                                    nestingTrivia));
    }

    /**
     * Convenience overload — empty {@code suggestRules}, {@code imports},
     * {@code recoverSets} and {@code checkpointRules}.
     *
     * @since 0.4.0
     */
    public static Result<Grammar> grammar(List<Rule> rules,
                                          Option<String> startRule,
                                          Option<Expression> whitespace,
                                          Option<Expression> word) {
        return grammar(rules, startRule, whitespace, word, List.of(), List.of(), Map.of(), Set.of());
    }

    /**
     * Backwards-compatible 6-arg canonical constructor. Defaults
     * {@code recoverSets} to an empty map and {@code checkpointRules} to
     * the empty set. Records require canonical-ctor visibility ≥ class
     * visibility, so this overload preserves the prior shape for existing
     * callers (tests, generators) constructing via {@code new Grammar(...)}.
     *
     * @since 0.6.0
     */
    public Grammar(List<Rule> rules,
                   Option<String> startRule,
                   Option<Expression> whitespace,
                   Option<Expression> word,
                   List<String> suggestRules,
                   List<Import> imports) {
        this(rules, startRule, whitespace, word, suggestRules, imports, Map.of(), Set.of());
    }

    /**
     * Backwards-compatible 7-arg canonical constructor. Defaults
     * {@code checkpointRules} to the empty set.
     *
     * @since 0.6.1
     */
    public Grammar(List<Rule> rules,
                   Option<String> startRule,
                   Option<Expression> whitespace,
                   Option<Expression> word,
                   List<String> suggestRules,
                   List<Import> imports,
                   Map<String, Set<Character>> recoverSets) {
        this(rules, startRule, whitespace, word, suggestRules, imports, recoverSets, Set.of(), Set.of(), Set.of());
    }

    /**
     * Backwards-compatible 8-arg canonical constructor. Defaults
     * {@code memoRules} to the empty set.
     *
     * @since 0.7.1
     */
    public Grammar(List<Rule> rules,
                   Option<String> startRule,
                   Option<Expression> whitespace,
                   Option<Expression> word,
                   List<String> suggestRules,
                   List<Import> imports,
                   Map<String, Set<Character>> recoverSets,
                   Set<String> checkpointRules) {
        this(rules, startRule, whitespace, word, suggestRules, imports, recoverSets, checkpointRules, Set.of(), Set.of());
    }

    /**
     * Backwards-compatible 9-arg canonical constructor. Defaults {@code parserRules} to the
     * empty set.
     *
     * @since 0.7.2
     */
    public Grammar(List<Rule> rules,
                   Option<String> startRule,
                   Option<Expression> whitespace,
                   Option<Expression> word,
                   List<String> suggestRules,
                   List<Import> imports,
                   Map<String, Set<Character>> recoverSets,
                   Set<String> checkpointRules,
                   Set<String> memoRules) {
        this(rules,
             startRule,
             whitespace,
             word,
             suggestRules,
             imports,
             recoverSets,
             checkpointRules,
             memoRules,
             Set.of());
    }

    /**
     * Backwards-compatible 10-arg canonical constructor. Defaults {@code nestingTrivia} to the
     * empty list.
     *
     * <p>This is the shape every pre-0.7.3 caller writes, so it carries the whole existing
     * call graph — the 7-, 8- and 9-arg constructors above all delegate here — and keeps
     * "declares no {@code %nest}" as the default a grammar gets without asking.
     *
     * @since 0.7.3
     */
    public Grammar(List<Rule> rules,
                   Option<String> startRule,
                   Option<Expression> whitespace,
                   Option<Expression> word,
                   List<String> suggestRules,
                   List<Import> imports,
                   Map<String, Set<Character>> recoverSets,
                   Set<String> checkpointRules,
                   Set<String> memoRules,
                   Set<String> parserRules) {
        this(rules,
             startRule,
             whitespace,
             word,
             suggestRules,
             imports,
             recoverSets,
             checkpointRules,
             memoRules,
             parserRules,
             List.of());
    }

    /**
     * Get rule by name.
     */
    public Option<Rule> rule(String name) {
        return rules.stream()
                    .filter(r -> r.name()
                                  .equals(name))
                    .findFirst()
                    .map(Option::some)
                    .orElse(Option.none());
    }

    /**
     * Get the effective start rule (first rule if not explicitly specified).
     */
    public Option<Rule> effectiveStartRule() {
        var explicitStart = startRule.flatMap(this::rule);

        if (explicitStart.isPresent()) {
            return explicitStart;
        }

        return rules.isEmpty()
               ? Option.none()
               : Option.some(rules.getFirst());
    }

    /**
     * Whether any rule uses a named capture, a capture scope or a back-reference. Their state lives
     * outside the token stream: generated parsers memoise nothing for such a grammar, and the incremental
     * engine never re-parses one subtree alone.
     */
    public boolean usesNamedCaptures() {
        return rules.stream()
                    .anyMatch(rule -> containsCapture(rule.expression()));
    }

    private static boolean containsCapture(Expression expr) {
        return switch (expr) {
            case Expression.Capture __ -> true;
            case Expression.CaptureScope __ -> true;
            case Expression.BackReference __ -> true;
            case Expression.Sequence seq -> seq.elements().stream().anyMatch(Grammar::containsCapture);
            case Expression.Choice ch -> ch.alternatives().stream().anyMatch(Grammar::containsCapture);
            case Expression.ZeroOrMore e -> containsCapture(e.expression());
            case Expression.OneOrMore e -> containsCapture(e.expression());
            case Expression.Optional e -> containsCapture(e.expression());
            case Expression.Repetition e -> containsCapture(e.expression());
            case Expression.And e -> containsCapture(e.expression());
            case Expression.Not e -> containsCapture(e.expression());
            case Expression.TokenBoundary e -> containsCapture(e.expression());
            case Expression.Ignore e -> containsCapture(e.expression());
            case Expression.Group e -> containsCapture(e.expression());
            default -> false;
        };
    }

    /**
     * Build a lookup map for efficient rule access.
     */
    public Map<String, Rule> ruleMap() {
        return rules.stream()
                    .collect(Collectors.toMap(Rule::name, r -> r));
    }

    /**
     * 0.2.9 — the set of directly left-recursive rule names in this grammar.
     * Computed on demand from {@link LeftRecursionAnalysis}. Empty when the
     * grammar has no LR rules (the common case). Engines and generators use
     * this set to wrap each LR rule's body in a Warth seed-and-grow loop.
     */
    public Set<String> leftRecursiveRules() {
        return LeftRecursionAnalysis.directLeftRecursiveRules(this);
    }

    /**
     * Run the validation checks against {@code candidate} and return either
     * {@code candidate} on success or a {@link Result.Failure} describing the
     * first offence. Pure function over the candidate's rule list.
     */
    private static Result<Grammar> validate(Grammar candidate) {
        var ruleNames = candidate.rules.stream().map(Rule::name).collect(Collectors.toSet());

        for (var rule : candidate.rules) {
            var undefinedRef = findUndefinedReference(rule.expression(), ruleNames);

            if (undefinedRef.isPresent()) {
                var ref = undefinedRef.unwrap();

                return new ParseError.SemanticError(ref.span().start(),
                                                    "Undefined rule reference: '" + ref.ruleName() + "'").result();
            }
        }

        var indirect = LeftRecursionAnalysis.findIndirectCycle(candidate);

        if (!indirect.isEmpty()) {
            var chain = String.join(" -> ", indirect);

            return new ParseError.SemanticError(SourceLocation.START,
                                                "indirect left-recursion detected in rule chain " + chain
                                               + "; not supported in 0.2.9").result();
        }

        return Result.success(candidate);
    }

    /**
     * Recursively find the first undefined rule reference in an expression.
     */
    private static Option<Expression.Reference> findUndefinedReference(Expression expr,
                                                                       java.util.Set<String> ruleNames) {
        return switch (expr) {
            case Expression.Reference ref -> ruleNames.contains(ref.ruleName())
                                             ? Option.none()
                                             : Option.some(ref);
            case Expression.Sequence seq -> seq.elements().stream().map(e -> findUndefinedReference(e, ruleNames)).filter(Option::isPresent).findFirst().orElse(Option.none());
            case Expression.Choice choice -> choice.alternatives().stream().map(e -> findUndefinedReference(e, ruleNames)).filter(Option::isPresent).findFirst().orElse(Option.none());
            case Expression.ZeroOrMore zom -> findUndefinedReference(zom.expression(), ruleNames);
            case Expression.OneOrMore oom -> findUndefinedReference(oom.expression(), ruleNames);
            case Expression.Optional opt -> findUndefinedReference(opt.expression(), ruleNames);
            case Expression.Repetition rep -> findUndefinedReference(rep.expression(), ruleNames);
            case Expression.And and -> findUndefinedReference(and.expression(), ruleNames);
            case Expression.Not not -> findUndefinedReference(not.expression(), ruleNames);
            case Expression.TokenBoundary tb -> findUndefinedReference(tb.expression(), ruleNames);
            case Expression.Ignore ign -> findUndefinedReference(ign.expression(), ruleNames);
            case Expression.Capture cap -> findUndefinedReference(cap.expression(), ruleNames);
            case Expression.CaptureScope cs -> findUndefinedReference(cs.expression(), ruleNames);
            case Expression.Group grp -> findUndefinedReference(grp.expression(), ruleNames);
            // Terminals - no nested expressions
            case Expression.Literal _ -> Option.none();
            case Expression.CharClass _ -> Option.none();
            case Expression.Any _ -> Option.none();
            case Expression.BackReference _ -> Option.none();
            case Expression.Dictionary _ -> Option.none();
            case Expression.Cut _ -> Option.none();
        };
    }
}
