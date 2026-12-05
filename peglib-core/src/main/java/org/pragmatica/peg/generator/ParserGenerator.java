package org.pragmatica.peg.generator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.pragmatica.lang.Cause;
import org.pragmatica.lang.Option;
import org.pragmatica.lang.Result;
import org.pragmatica.lang.Unit;
import org.pragmatica.peg.grammar.Expression;
import org.pragmatica.peg.grammar.Grammar;
import org.pragmatica.peg.grammar.Rule;
import org.pragmatica.peg.lexer.DfaBuilder;
import org.pragmatica.peg.lexer.RuleClassifier;
import org.pragmatica.peg.lexer.RuleKind;


/**
 * Phase B.3 — emit a standalone Java source file that mirrors recursive descent
 * over a {@link org.pragmatica.peg.token.TokenArray TokenArray}, building a
 * {@link org.pragmatica.peg.cst.CstArray CstArray} via
 * {@link org.pragmatica.peg.cst.CstArrayBuilder CstArrayBuilder}.
 *
 * <p>One {@code parse<RuleName>(int parent)} method is emitted per PARSER- (or
 * MIXED-) classified rule. Rule references in expression bodies dispatch to the
 * sibling {@code parse<Reference>} method; lexer-rule references and inline
 * literals consume one token of the matching kind. The entry point
 * {@code parse(TokenArray tokens)} parses the grammar's effective start rule
 * and returns the populated {@code CstArray}.
 *
 * <p>Phase B.4 — the public entry point is now
 * {@code static ParseResult parse(TokenArray tokens)}: a CST is always
 * returned, with an empty diagnostics list on the happy path. On error the
 * generator's panic-mode recovery walks forward to the next default sync
 * token (one of {@code ; , } ) ]} when the grammar uses those literals),
 * appends an Error-flagged node spanning the skipped range, records a
 * {@link org.pragmatica.peg.diagnostic.Diagnostic Diagnostic}, and
 * resumes parsing from the post-sync position. {@code ParseException} stays
 * an internal control-flow vehicle and is never observable to callers.
 */
public final class ParserGenerator {
    /**
     * Phase B.4 default sync-set: punctuation literals every reasonable grammar
     * uses as a statement / clause terminator. Any literal not present in the
     * grammar's inline-literal table is silently skipped — sync-set membership
     * is best-effort and a missing entry simply means recovery falls through to
     * the next sync token (or EOF).
     */
    private static final List<String> DEFAULT_SYNC_LITERALS = List.of(";", ",", "}", ")", "]");

    private ParserGenerator() {}

    public sealed interface ParserGenerationError extends Cause permits ParserGenerationError.InvalidIdentifier, ParserGenerationError.NoStartRule, ParserGenerationError.StartRuleNotParser, ParserGenerationError.UnsupportedExpression, ParserGenerationError.UnknownLiteral, ParserGenerationError.UnknownReference, ParserGenerationError.SkippedRuleReferenced {
        record InvalidIdentifier(String component, String value) implements ParserGenerationError {
            @Override
            public String message() {
                return "Invalid Java identifier for " + component + ": '" + value + "'";
            }
        }

        record NoStartRule() implements ParserGenerationError {
            @Override
            public String message() {
                return "Grammar has no rules; cannot determine start rule";
            }
        }

        record StartRuleNotParser(String name, RuleKind actual) implements ParserGenerationError {
            @Override
            public String message() {
                return "Start rule '" + name
                     + "' is classified as " + actual
                     + " (expected PARSER or MIXED); generated parser cannot dispatch into it";
            }
        }

        record UnsupportedExpression(String ruleName, String expressionKind, String detail) implements ParserGenerationError {
            @Override
            public String message() {
                return "Cannot emit parser for rule '" + ruleName
                     + "': unsupported expression " + expressionKind
                     + " (" + detail
                     + ")";
            }
        }

        record UnknownLiteral(String ruleName, String literalText) implements ParserGenerationError {
            @Override
            public String message() {
                return "Rule '" + ruleName
                     + "' references inline literal '" + literalText
                     + "' that has no allocated token kind — DFA build inconsistent";
            }
        }

        record UnknownReference(String ruleName, String referencedRule) implements ParserGenerationError {
            @Override
            public String message() {
                return "Rule '" + ruleName + "' references undefined rule '" + referencedRule + "'";
            }
        }

        /**
         * 0.6.2 — loud guard. A PARSER/MIXED rule references a LEXER rule that
         * was assigned a token kind but skipped by the DFA builder (unsupported
         * lookahead / non-regular body) and has neither an alias set nor an
         * inline-expansion path. The lexer can never produce that kind, so the
         * generated reference {@code if (peek() != KIND_X)} would always fail —
         * silently breaking every use of the rule. Fail generation naming both
         * rules instead of emitting a broken parser.
         */
        record SkippedRuleReferenced(String ruleName, String referencedRule, String reason) implements ParserGenerationError {
            @Override
            public String message() {
                return "Rule '" + ruleName
                     + "' references LEXER rule '" + referencedRule
                     + "' which was assigned a token kind but the lexer cannot produce it (skipped by the "
                     + "DFA builder) and it has no alias or inline-expansion path. The generated reference would "
                     + "never match. Original skip reason: " + reason;
            }
        }
    }

    public record GeneratedParser(String packageName, String className, String source) {
        public String fullyQualifiedName() {
            return packageName.isEmpty()
                   ? className
                   : packageName + "." + className;
        }
    }

    public static Result<GeneratedParser> generate(Grammar grammar,
                                                   RuleClassifier.Classification classification,
                                                   DfaBuilder.TokenKindAssignment kinds,
                                                   String packageName,
                                                   String className) {
        return generate(grammar, classification, kinds, Map.of(), packageName, className);
    }

    /**
     * 0.6.2 — generation with the DFA builder's skipped-rule reasons (rule name →
     * skip reason). References to a skipped LEXER rule that has a live token kind
     * but no alias / inline-expansion path are rejected with
     * {@link ParserGenerationError.SkippedRuleReferenced} rather than silently
     * emitting a dead-kind match. The {@link #generate(Grammar, RuleClassifier.Classification,
     * DfaBuilder.TokenKindAssignment, String, String) 5-arg overload} passes an empty
     * map (no guard) for callers that only inspect generated source.
     */
    public static Result<GeneratedParser> generate(Grammar grammar,
                                                   RuleClassifier.Classification classification,
                                                   DfaBuilder.TokenKindAssignment kinds,
                                                   Map<String, String> skippedReasons,
                                                   String packageName,
                                                   String className) {
        // Internal entry: callers are PegParser/tests with validated inputs.
        if (!isValidQualifiedPackage(packageName)) {
            return new ParserGenerationError.InvalidIdentifier("packageName", String.valueOf(packageName)).result();
        }

        if (!isValidIdentifier(className)) {
            return new ParserGenerationError.InvalidIdentifier("className", String.valueOf(className)).result();
        }

        var startRuleOpt = grammar.effectiveStartRule();

        if (startRuleOpt.isEmpty()) {
            return new ParserGenerationError.NoStartRule().result();
        }

        var startRule = startRuleOpt.unwrap();
        var startKind = classification.kinds().get(startRule.name());

        if (startKind != RuleKind.PARSER && startKind != RuleKind.MIXED) {
            return new ParserGenerationError.StartRuleNotParser(startRule.name(), startKind).result();
        }

        return new Renderer(grammar, classification, kinds, skippedReasons, packageName, className).render();
    }

    /** Render the full parser source. Stateful to keep helper methods readable. */
    /**
     * Whether a lookahead over {@code expr} is elided by the generator. Public so the analyzer
     * judges a grammar by the generator's own rule instead of a copy of it.
     */
    public static boolean isCharLevelOnly(Expression expr) {
        return Renderer.isCharLevelOnly(expr);
    }

    /** Inclusive ranges a character-class pattern lists, exactly as the generated test expands them. */
    public static int[][] charClassRanges(String pattern, boolean caseInsensitive) {
        return Renderer.parseCharClassRanges(pattern, caseInsensitive);
    }

    private static final class Renderer {
        private final Grammar grammar;
        private final RuleClassifier.Classification classification;
        private final DfaBuilder.TokenKindAssignment kinds;
        private final String packageName;
        private final String className;
        private final Map<String, Rule> ruleMap;
        private final List<Rule> parserRules;
        private final Map<String, Integer> parserRuleKinds;
        private final String[] ruleTable;
        private final Set<Integer> usedTokenKinds;
        // Phase B.5 — names of rules whose alias set is large enough that
        // emitAliasMatch chose the binarySearch path. We collect them so the
        // header can emit the corresponding sorted constant arrays.
        private final Set<String> aliasArrays;
        // Phase 0.6.0 — identifier-fallback constant arrays. Keyed by the
        // skip-prefix rule name (e.g. "Identifier"); value is the sorted
        // int[] of acceptable kinds (idKind + all fallback kinds).
        private final Map<String, int[]> idFallbackArrays;

        // 0.6.2 — DFA-builder skipped-rule reasons (rule name → reason). Used to
        // reject references to a skipped LEXER rule with a dead token kind.
        private final Map<String, String> skippedReasons;

        /**
         * 0.7.1 — rules the grammar declares via {@code %memo RuleName}: their successful
         * parse is memoised at a token position via {@code CstArrayBuilder.memoArm} /
         * {@code memoTryReplay}, so grammar shapes that re-parse the same substructure
         * through different enclosing rules replay the subtree instead of re-parsing it.
         * The motivating case is Java's JLS 14.8 statement-expression restriction: the
         * re-parse goes through different rules ({@code Postfix} vs
         * {@code Primary CallChain}), so the shareable unit is the argument list both
         * parse at the same position — {@code %memo Args} — not Postfix itself. Forced
         * empty when the grammar uses named captures anywhere: replay skips capture
         * registration, so memoising a capture-bearing grammar would silently change
         * back-reference behaviour.
         */
        private final Set<String> memoRules;

        Renderer(Grammar grammar,
                 RuleClassifier.Classification classification,
                 DfaBuilder.TokenKindAssignment kinds,
                 Map<String, String> skippedReasons,
                 String packageName,
                 String className) {
            this.grammar = grammar;
            this.classification = classification;
            this.kinds = kinds;
            this.skippedReasons = skippedReasons;
            this.packageName = packageName;
            this.className = className;
            this.ruleMap = grammar.ruleMap();
            this.parserRules = collectParserRules(grammar, classification);
            // Phase E.1 — share the kind allocation with VisitorGenerator via the
            // public static helper so both generators agree on RULE_*_KIND indices.
            this.parserRuleKinds = allocateParserRuleKinds(grammar, classification);
            this.ruleTable = parserRules.stream().map(Rule::name).toArray(String[]::new);
            this.usedTokenKinds = new LinkedHashSet<>();
            this.aliasArrays = new LinkedHashSet<>();
            this.idFallbackArrays = new LinkedHashMap<>();
            this.memoRules = computeMemoRules(grammar);
        }

        private static Set<String> computeMemoRules(Grammar grammar) {
            if (grammar.memoRules().isEmpty()) {
                return Set.of();
            }
            // Replay skips capture registration, so a grammar that uses captures anywhere memoises nothing.
            if (grammar.usesNamedCaptures()) {
                return Set.of();
            }

            return Set.copyOf(grammar.memoRules());
        }

        Result<GeneratedParser> render() {
            // First pass: emit each rule body into a per-rule buffer. We collect the
            // bodies before stitching the source so the header (KIND constants) can
            // include only kinds that are actually referenced.
            var bodies = new ArrayList<String>(parserRules.size());

            for (var rule : parserRules) {
                var bodyResult = renderRuleBody(rule);

                if (!bodyResult.isSuccess()) {
                    return bodyResult.map(__ -> (GeneratedParser) null);
                }

                bodies.add(bodyResult.unwrap());
            }
            // Phase B.4 — compute the default sync-set token kinds. We look up each
            // default punctuation literal in the inline-literal table; missing literals
            // (the grammar didn't use them) are silently skipped — sync-set membership
            // is best-effort. Newline-bearing whitespace is left for a follow-up.
            //
            // 0.6.0 — if the grammar declares a {@code %recover [chars] StartRule}
            // directive for the effective start rule, the per-rule sync set
            // overrides the default for DEFAULT_SYNC.
            //
            // 0.6.1 — Item B — per-rule sync sets. For every rule with a
            // non-empty {@code %recover} entry resolving to ≥1 known inline-literal
            // kind, emit a {@code SYNC_<RuleName>} array. The generated parser
            // tracks {@code lastFailedRuleKind} (updated by {@code fail()} when
            // it advances the furthest-failure position) and dispatches via
            // {@code syncForRule(ruleKind)} at recovery time. This lets nested
            // rule failures recover on rule-specific sync sets while the outer
            // panic-mode loop remains top-level.
            var inlineLiterals = kinds.inlineLiteralToKind();
            var syncKindSet = new TreeSet<Integer>();
            var startRuleName = grammar.effectiveStartRule().unwrap().name();
            var ruleRecoverSet = grammar.recoverSets().get(startRuleName);

            if (ruleRecoverSet != null && !ruleRecoverSet.isEmpty()) {
                for (var ch : ruleRecoverSet) {
                    var k = inlineLiterals.get(String.valueOf(ch) + "/cs");

                    if (k != null) {
                        syncKindSet.add(k);
                        usedTokenKinds.add(k);
                    }
                }
            } else {
                for (var literal : DEFAULT_SYNC_LITERALS) {
                    var k = inlineLiterals.get(literal + "/cs");

                    if (k != null) {
                        syncKindSet.add(k);
                        usedTokenKinds.add(k);
                    }
                }
            }

            var syncKinds = syncKindSet.stream().mapToInt(Integer::intValue).toArray();
            // Per-rule sync sets: only emit for rules with non-empty recoverSets
            // that resolve to at least one inline-literal kind AND that are
            // parser/mixed rules (the lookup is keyed by RULE_<Name>_KIND).
            // Start rule is excluded — its set IS the DEFAULT_SYNC above.
            var perRuleSync = new LinkedHashMap<String, int[]>();

            for (var entry : grammar.recoverSets().entrySet()) {
                var ruleName = entry.getKey();

                if (ruleName.equals(startRuleName)) {
                    continue;
                }

                if (!parserRuleKinds.containsKey(ruleName)) {
                    continue;
                }

                var chars = entry.getValue();

                if (chars == null || chars.isEmpty()) {
                    continue;
                }

                var perKindSet = new TreeSet<Integer>();

                for (var ch : chars) {
                    var k = inlineLiterals.get(String.valueOf(ch) + "/cs");

                    if (k != null) {
                        perKindSet.add(k);
                        usedTokenKinds.add(k);
                    }
                }

                if (!perKindSet.isEmpty()) {
                    perRuleSync.put(ruleName,
                                    perKindSet.stream().mapToInt(Integer::intValue).toArray());
                }
            }
            // ERROR sentinel kind sits at index ruleTable.length (one past the user
            // rules); we append "ERROR" to the emitted RULE_TABLE so kindNameAt
            // resolves it.
            var errorKindIndex = ruleTable.length;
            var sb = new StringBuilder(8 * 1024);

            if (!packageName.isEmpty()) {
                sb.append("package ").append(packageName).append(";\n\n");
            }

            sb.append("import java.util.ArrayList;\n");
            sb.append("import java.util.LinkedHashMap;\n");
            sb.append("import java.util.List;\n");
            sb.append("import java.util.Map;\n");
            sb.append("import org.pragmatica.peg.token.TokenArray;\n");
            sb.append("import org.pragmatica.peg.cst.CstArray;\n");
            sb.append("import org.pragmatica.peg.cst.CstArrayBuilder;\n");
            sb.append("import org.pragmatica.peg.cst.ParseResult;\n");
            sb.append("import org.pragmatica.peg.diagnostic.Diagnostic;\n\n");
            sb.append("public final class ").append(className).append(" {\n\n");
            // RULE_TABLE — names, used by CstArray for kindNameAt. The trailing
            // "ERROR" entry is the sentinel kind for recovery-emitted nodes; the
            // very last entry "_ROOT" is the synthetic-root sentinel under which
            // the start-rule call(s) and any recovery Error nodes are attached.
            sb.append("    private static final String[] RULE_TABLE = {");
            for (var i = 0; i < ruleTable.length; i++) {
                if (i > 0) {
                    sb.append(", ");
                }

                sb.append('"').append(escapeJavaString(ruleTable[i])).append('"');
            }

            if (ruleTable.length > 0) {
                sb.append(", ");
            }

            sb.append("\"ERROR\", \"_ROOT\"};\n\n");
            // Per-rule kind constants.
            for (var entry : parserRuleKinds.entrySet()) {
                sb.append("    private static final int RULE_")
                  .append(entry.getKey())
                  .append("_KIND = ")
                  .append(entry.getValue())
                  .append(";\n");
            }

            sb.append("    private static final int RULE_ERROR_KIND = ").append(errorKindIndex).append(";\n");
            sb.append("    private static final int RULE_ROOT_KIND = ").append(errorKindIndex + 1).append(";\n");
            sb.append("\n");
            // Per-token-kind constants — referenced by parse methods.
            // Use kindNameTable for stable, debuggable names.
            var nameTable = kinds.kindNameTable();

            for (var k : usedTokenKinds) {
                if (k < 0 || k >= nameTable.length) {
                    continue;
                }

                sb.append("    private static final int KIND_")
                  .append(sanitize(nameTable[k]))
                  .append(" = ")
                  .append(k)
                  .append(";\n");
            }

            sb.append("\n");
            // Sync-set: sorted ascending so we can use binarySearch for contains-check.
            sb.append("    private static final int[] DEFAULT_SYNC = new int[] {");
            for (var i = 0; i < syncKinds.length; i++) {
                if (i > 0) {
                    sb.append(", ");
                }

                sb.append(syncKinds[i]);
            }

            sb.append("};\n\n");
            // 0.6.1 — Item B — per-rule SYNC_<RuleName> arrays. Sorted ascending
            // for binarySearch in nextSyncToken.
            for (var entry : perRuleSync.entrySet()) {
                var ruleName = entry.getKey();
                var arr = entry.getValue();

                sb.append("    private static final int[] SYNC_").append(sanitize(ruleName)).append(" = new int[] {");
                for (var i = 0; i < arr.length; i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }

                    sb.append(arr[i]);
                }

                sb.append("};\n");
            }

            if (!perRuleSync.isEmpty()) {
                sb.append("\n");
            }
            // Phase B.5 — emit per-rule sorted alias arrays for binarySearch path.
            // Linear-OR alias guards (≤4 entries) inline their kinds and don't need
            // an array.
            if (!aliasArrays.isEmpty()) {
                var aliasMap = kinds.ruleNameToAliasKinds();

                for (var ruleName : aliasArrays) {
                    var aliasKinds = aliasMap.get(ruleName);

                    if (aliasKinds == null) {
                        continue;
                    }

                    sb.append("    private static final int[] ALIAS_")
                      .append(sanitize(ruleName))
                      .append(" = new int[] {");
                    for (var i = 0; i < aliasKinds.length; i++) {
                        if (i > 0) {
                            sb.append(", ");
                        }

                        sb.append(aliasKinds[i]);
                    }

                    sb.append("};\n");
                }

                sb.append("\n");
            }
            // Phase 0.6.0 — emit identifier-fallback constant arrays.
            if (!idFallbackArrays.isEmpty()) {
                for (var entry : idFallbackArrays.entrySet()) {
                    var ruleName = entry.getKey();
                    var arr = entry.getValue();

                    sb.append("    private static final int[] IDFALL_")
                      .append(sanitize(ruleName))
                      .append(" = new int[] {");
                    for (var i = 0; i < arr.length; i++) {
                        if (i > 0) {
                            sb.append(", ");
                        }

                        sb.append(arr[i]);
                    }

                    sb.append("};\n");
                }

                sb.append("\n");
            }
            // Instance state.
            sb.append("    private final TokenArray tokens;\n");
            sb.append("    private final CstArrayBuilder cst;\n");
            sb.append("    private final List<Diagnostic> diagnostics;\n");
            sb.append("    private int pos;\n");
            // Phase 0.6.0-perf — mutable furthest-failure state. fail() updates
            // these; emitRecoveryError reads them. Replaces the throw-on-fail
            // ParseException control flow.
            sb.append("    private int errorTok;\n");
            sb.append("    private String expected;\n");
            sb.append("    private int lastReportedTok;\n");
            // Issue #51 — one past the furthest token any thrown-away parse work has looked at. Every
            // backtrack raises it to the position being abandoned, which is at or past every token that
            // work examined; each rule node records it at begin, and the incremental engine compares it
            // with the first token an edit changed.
            sb.append("    private int discardedReach;\n");
            if (!memoRules.isEmpty()) {
                sb.append("    private int memoErrorTok = -1;\n");
                sb.append("    private String memoExpected;\n");
                sb.append("    private int memoFailedRuleKind = -1;\n");
            }
            // 0.6.1 — Item B — rule-kind of the enclosing rule at the deepest
            // recorded failure. Used by syncForRule() at recovery time to pick
            // the appropriate SYNC_<RuleName> array.
            sb.append("    private int lastFailedRuleKind;\n");
            // 0.6.1 — Item D — named captures runtime. Each entry maps a capture
            // name to {startByte, endByte} into tokens.input(). BackReference
            // matches by source-span equality (re-scans the next bytes of input
            // against the captured substring). CaptureScope snapshots the map on
            // entry and unconditionally restores on exit (matches 0.5.x
            // PegEngine.parseCaptureScope which always restores regardless of
            // inner success/failure). Within a single Choice's alternatives,
            // captures from failed alternatives persist into later alternatives
            // — Capture only sets on inner-expression success, so a partial
            // alternative whose capture's inner expression matched but whose
            // later steps failed will leave its capture visible (matches 0.5.x
            // PegEngine.parseCapture which only invokes setCapture on success).
            sb.append("    private final java.util.Map<String, long[]> captures = new java.util.HashMap<>();\n");
            sb.append("    private final java.util.ArrayDeque<java.util.Map<String, long[]>> captureScopeStack = new java.util.ArrayDeque<>();\n");
            // 0.6.1 — Item G — diagnostic cap. parseWithRecovery exits its loop once
            // diagnostics.size() reaches this value. Integer.MAX_VALUE = no cap.
            sb.append("    private final int maxDiagnostics;\n\n");
            // Constructor.
            sb.append("    private ").append(className).append("(TokenArray tokens, int maxDiagnostics) {\n");
            sb.append("        this.tokens = tokens;\n");
            sb.append("        this.cst = new CstArrayBuilder(tokens.input(), tokens, RULE_TABLE);\n");
            sb.append("        this.diagnostics = new ArrayList<>();\n");
            sb.append("        this.pos = tokens.nextNonTrivia(0);\n");
            sb.append("        this.errorTok = -1;\n");
            sb.append("        this.expected = null;\n");
            sb.append("        this.lastReportedTok = -1;\n");
            sb.append("        this.lastFailedRuleKind = -1;\n");
            // Negative cap = no cap (Integer.MAX_VALUE). 0 is honored as zero.
            sb.append("        this.maxDiagnostics = maxDiagnostics < 0 ? Integer.MAX_VALUE : maxDiagnostics;\n");
            sb.append("    }\n\n");
            // Public entry point — Phase B.4 returns ParseResult unconditionally.
            var startName = grammar.effectiveStartRule().unwrap().name();

            sb.append("    public static ParseResult parse(TokenArray tokens) {\n");
            // No defensive null check on tokens: the only public caller path is
            // CompiledParser.parse(TokenArray), which receives a TokenArray
            // freshly produced by the lexer.
            sb.append("        return parse(tokens, Integer.MAX_VALUE);\n");
            sb.append("    }\n\n");
            // 0.6.1 — Item G — capped-diagnostics entry point. parseWithRecovery
            // exits once diagnostics.size() reaches maxDiagnostics.
            //   maxDiagnostics == 0: zero diagnostics recorded; loop exits at the
            //                        first error site without recording it.
            //   maxDiagnostics  < 0: treated as no cap (Integer.MAX_VALUE).
            sb.append("    public static ParseResult parse(TokenArray tokens, int maxDiagnostics) {\n");
            sb.append("        ")
              .append(className)
              .append(" p = new ")
              .append(className)
              .append("(tokens, maxDiagnostics);\n");
            sb.append("        int rootIdx = p.parseWithRecovery();\n");
            sb.append("        CstArray cstArr = p.cst.build(rootIdx);\n");
            sb.append("        return new ParseResult(cstArr, p.diagnostics);\n");
            sb.append("    }\n\n");
            // Phase D.1.2 — partial parse from a specific rule starting at a specific
            // token index. Used by the incremental engine to reparse only the subtree
            // rooted at a checkpoint after an edit. The returned CST always wraps the
            // parsed subtree under the synthetic _ROOT so error recovery can attach
            // sibling Error nodes the same way the full parse does.
            sb.append("    public static ParseResult parseRuleFrom(TokenArray tokens, int fromTokenIdx, int ruleKind) {\n");
            // No defensive null/range checks: the only caller is the incremental
            // engine, which passes a validated tokens array and an index in
            // [0, tokens.count()]. An out-of-range fromTokenIdx surfaces via the
            // !ok recovery branch (synthetic Error node + diagnostic).
            // Partial parse is uncapped by design (incremental reparse must report
            // every diagnostic from the reparsed subtree).
            sb.append("        ")
              .append(className)
              .append(" p = new ")
              .append(className)
              .append("(tokens, Integer.MAX_VALUE);\n");
            sb.append("        p.pos = tokens.nextNonTrivia(fromTokenIdx);\n");
            sb.append("        int rootFirstTok = p.pos < tokens.count() ? p.pos : (tokens.count() == 0 ? 0 : tokens.count() - 1);\n");
            sb.append("        int rootIdx = p.cst.beginNode(RULE_ROOT_KIND, rootFirstTok, -1);\n");
            sb.append("        boolean ok = parseByKind(p, ruleKind, rootIdx);\n");
            sb.append("        if (!ok) {\n");
            sb.append("            p.reportFailure(true, p.pos);\n");
            sb.append("        }\n");
            sb.append("        int rootLastTok;\n");
            sb.append("        if (tokens.count() == 0) {\n");
            sb.append("            rootLastTok = 0;\n");
            sb.append("        } else if (p.pos > rootFirstTok && p.pos <= tokens.count()) {\n");
            sb.append("            rootLastTok = p.pos - 1;\n");
            sb.append("        } else {\n");
            sb.append("            rootLastTok = rootFirstTok;\n");
            sb.append("        }\n");
            sb.append("        if (rootLastTok < rootFirstTok) rootLastTok = rootFirstTok;\n");
            sb.append("        p.cst.endNode(rootIdx, rootLastTok);\n");
            // The root carries how far the subtree's own thrown-away work looked, for the nodes after it.
            sb.append("        p.cst.setPriorReach(rootIdx, p.discardedReach);\n");
            sb.append("        CstArray cstArr = p.cst.build(rootIdx);\n");
            sb.append("        return new ParseResult(cstArr, p.diagnostics);\n");
            sb.append("    }\n\n");
            // Switch table for partial-parse dispatch: maps rule-kind constant to
            // the corresponding parseFoo invocation.
            sb.append("    private static boolean parseByKind(")
              .append(className)
              .append(" p, int kind, int parent) {\n");
            sb.append("        switch (kind) {\n");
            for (var entry : parserRuleKinds.entrySet()) {
                sb.append("            case RULE_")
                  .append(entry.getKey())
                  .append("_KIND: return p.parse")
                  .append(entry.getKey())
                  .append("(parent);\n");
            }
            // Unknown rule-kind: surface as a parse failure so the caller's
            // recovery branch emits an Error node + diagnostic, matching the
            // contract for any other parse-time mismatch. No exception thrown.
            sb.append("            default: return false;\n");
            sb.append("        }\n");
            sb.append("    }\n\n");
            // ruleKinds() — exposes the rule-name to kind mapping so callers
            // (incremental engine, tooling) can look up the kind constant for a
            // rule by name without reading the generated source.
            sb.append("    public static Map<String, Integer> ruleKinds() {\n");
            sb.append("        Map<String, Integer> m = new LinkedHashMap<>();\n");
            for (var entry : parserRuleKinds.entrySet()) {
                sb.append("        m.put(\"")
                  .append(escapeJavaString(entry.getKey()))
                  .append("\", RULE_")
                  .append(entry.getKey())
                  .append("_KIND);\n");
            }

            sb.append("        return m;\n");
            sb.append("    }\n\n");
            // Phase B.3.1 — full-consumption recovery loop.
            //
            // We always synthesize a top-level "_ROOT" wrapper node so the CST has a
            // single root regardless of how many start-rule attempts and recovery
            // Error nodes accumulate. Each iteration tries the start rule from the
            // current position; on success we skip trailing trivia and either stop
            // (all consumed) or loop again to attack the remaining tokens. On
            // failure (ParseException) we roll back partial CST, walk to the next
            // sync token (or EOF), emit an Error node spanning the skipped range,
            // record a Diagnostic, and resume.
            //
            // Critically, a SUCCESSFUL start-rule call that leaves trailing content
            // tokens unconsumed is NOT silently accepted: we record a "trailing
            // input" diagnostic, emit an Error node covering the unconsumed region,
            // and continue. This surfaces parser/grammar gaps that the previous
            // permissive contract was hiding.
            sb.append("    private int parseWithRecovery() {\n");
            sb.append("        // Synthetic root spanning the whole token stream. All start-rule\n");
            sb.append("        // attempts and recovery Error nodes attach to it as children.\n");
            sb.append("        int rootFirstTok = pos < tokens.count() ? pos : 0;\n");
            sb.append("        int root = cst.beginNode(RULE_ROOT_KIND, rootFirstTok, -1);\n");
            sb.append("        boolean firstAttempt = true;\n");
            sb.append("        while (true) {\n");
            sb.append("            // Skip any leading trivia at the current position before deciding\n");
            sb.append("            // whether anything remains to parse.\n");
            sb.append("            while (pos < tokens.count() && tokens.isTrivia(pos)) pos++;\n");
            sb.append("            if (pos >= tokens.count()) {\n");
            sb.append("                // Empty or all-trivia input. That is only an error if the start\n");
            sb.append("                // rule cannot match empty — a nullable start rule legitimately\n");
            sb.append("                // succeeds here (Java's CompilationUnit does: a file holding\n");
            sb.append("                // nothing but a license header is a valid compilation unit).\n");
            sb.append("                // So attempt it once and report only on a genuine failure.\n");
            sb.append("                //\n");
            sb.append("                // The break below stays UNCONDITIONAL: we are at end-of-input, so\n");
            sb.append("                // a nullable start rule that consumes nothing must not be retried.\n");
            sb.append("                if (firstAttempt) {\n");
            sb.append("                    int beforeNodesEmpty = cst.currentNodeCount();\n");
            sb.append("                    errorTok = -1;\n");
            sb.append("                    expected = null;\n");
            sb.append("                    lastFailedRuleKind = -1;\n");
            sb.append("                    if (!parse").append(startName).append("(root)) {\n");
            sb.append("                        cst.truncate(beforeNodesEmpty);\n");
            sb.append("                        if (diagnostics.size() < maxDiagnostics) {\n");
            sb.append("                            int off = tokens.count() == 0 ? 0 : tokens.startAt(0);\n");
            sb.append("                            diagnostics.add(Diagnostic.error(off, 1,\n");
            sb.append("                                \"empty input\", \"start of " + escapeJavaString(startName)
                     + "\", \"<end-of-input>\"));\n");
            sb.append("                        }\n");
            sb.append("                    }\n");
            sb.append("                }\n");
            sb.append("                break;\n");
            sb.append("            }\n");
            sb.append("            firstAttempt = false;\n");
            sb.append("            int beforeNodes = cst.currentNodeCount();\n");
            sb.append("            int beforePos = pos;\n");
            sb.append("            // Phase 0.6.0-perf — reset furthest-failure tracker before each\n");
            sb.append("            // attempt so the recorded diagnostic reflects this iteration.\n");
            sb.append("            errorTok = -1;\n");
            sb.append("            expected = null;\n");
            sb.append("            lastFailedRuleKind = -1;\n");
            sb.append("            boolean parsedOk = parse").append(startName).append("(root);\n");
            sb.append("            if (!parsedOk) {\n");
            sb.append("                // Roll back any partial CST built by the failed start-rule call.\n");
            sb.append("                cst.truncate(beforeNodes);\n");
            sb.append("                emitRecoveryError(root, beforePos);\n");
            sb.append("            } else if (pos == beforePos) {\n");
            sb.append("                // Start rule succeeded without consuming any token. Force\n");
            sb.append("                // progress by skipping one token under an Error node, else we\n");
            sb.append("                // loop forever on the same position.\n");
            sb.append("                emitForcedAdvanceError(root, beforePos);\n");
            sb.append("            } else {\n");
            sb.append("                // The start rule succeeded but did not consume the whole stream.\n");
            sb.append("                // Looping would silently re-parse the remainder as a SECOND\n");
            sb.append("                // start-rule application, accepting a file that is really two\n");
            sb.append("                // concatenated documents. For Java that hides real errors: in\n");
            sb.append("                // 'import a.B;; import c.D;' the stray ';' is a type declaration\n");
            sb.append("                // (JLS 7.3), so the following import is illegal — yet both halves\n");
            sb.append("                // parse as valid compilation units on their own.\n");
            sb.append("                //\n");
            sb.append("                // Record the trailing-input diagnostic here, then keep looping so\n");
            sb.append("                // the remainder still lands in the CST: callers that reconstruct\n");
            sb.append("                // source from the tree depend on full coverage.\n");
            sb.append("                int trailTok = pos;\n");
            sb.append("                while (trailTok < tokens.count() && tokens.isTrivia(trailTok)) trailTok++;\n");
            sb.append("                if (trailTok < tokens.count()) reportFailure(false, trailTok);\n");
            sb.append("            }\n");
            sb.append("            if (!parsedOk && pos == beforePos) {\n");
            sb.append("                // Recovery couldn't move past the failing token (no sync, no EOF\n");
            sb.append("                // beyond, etc.); break to avoid an infinite loop.\n");
            sb.append("                break;\n");
            sb.append("            }\n");
            // 0.6.1 — Item G — diagnostic cap. Check AFTER the emit calls; they are
            // internally guarded so cap==0 records zero. We still break here to
            // stop attempting further start-rule iterations once the cap is hit.
            sb.append("            if (diagnostics.size() >= maxDiagnostics) {\n");
            sb.append("                break;\n");
            sb.append("            }\n");
            sb.append("            // Loop to either consume more input via another start-rule call or\n");
            sb.append("            // to record additional trailing-input diagnostics.\n");
            sb.append("        }\n");
            sb.append("        // Close the synthetic root over [rootFirstTok, lastConsumedTok]. If\n");
            sb.append("        // no token was consumed (empty input) the span is a degenerate\n");
            sb.append("        // [rootFirstTok, rootFirstTok] which the builder accepts.\n");
            sb.append("        int rootLastTok;\n");
            sb.append("        if (tokens.count() == 0) {\n");
            sb.append("            rootLastTok = 0;\n");
            sb.append("        } else if (pos > 0 && pos <= tokens.count()) {\n");
            sb.append("            rootLastTok = pos - 1;\n");
            sb.append("        } else {\n");
            sb.append("            rootLastTok = rootFirstTok;\n");
            sb.append("        }\n");
            sb.append("        if (rootLastTok < rootFirstTok) rootLastTok = rootFirstTok;\n");
            sb.append("        cst.endNode(root, rootLastTok);\n");
            sb.append("        return root;\n");
            sb.append("    }\n\n");
            // Recovery-error helper: emit Error node spanning [failedTok..syncTok]
            // and record a Diagnostic. Used by parseWithRecovery on a false return
            // from the start rule. The Diagnostic comes from reportFailure.
            sb.append("    private void emitRecoveryError(int parent, int beforePos) {\n");
            sb.append("        int failedTok = pos < tokens.count() ? pos : tokens.count() - 1;\n");
            sb.append("        int syncTok = nextSyncToken(pos);\n");
            sb.append("        int skipFirst = failedTok >= 0 ? failedTok : 0;\n");
            sb.append("        int skipLast;\n");
            sb.append("        int newPos;\n");
            sb.append("        if (syncTok < tokens.count()) {\n");
            sb.append("            skipLast = syncTok;\n");
            sb.append("            newPos = tokens.nextNonTrivia(syncTok + 1);\n");
            sb.append("        } else {\n");
            sb.append("            skipLast = tokens.count() - 1;\n");
            sb.append("            newPos = tokens.count();\n");
            sb.append("        }\n");
            sb.append("        if (skipLast < skipFirst) skipLast = skipFirst;\n");
            sb.append("        if (skipFirst >= 0 && skipFirst < tokens.count()) {\n");
            sb.append("            int errIdx = cst.beginNode(RULE_ERROR_KIND, skipFirst, parent);\n");
            sb.append("            cst.endNode(errIdx, skipLast);\n");
            sb.append("            cst.setFlag(errIdx, CstArray.FLAG_ERROR);\n");
            sb.append("        }\n");
            sb.append("        reportFailure(true, failedTok);\n");
            sb.append("        pos = newPos;\n");
            sb.append("    }\n\n");
            // Forced-advance helper: when the start rule succeeded but consumed no
            // tokens we still must move forward to terminate the loop. Skip one
            // content token under an Error node and record a diagnostic so the
            // caller knows the parse couldn't progress.
            sb.append("    private void emitForcedAdvanceError(int parent, int atPos) {\n");
            sb.append("        if (atPos < 0 || atPos >= tokens.count()) return;\n");
            sb.append("        int errIdx = cst.beginNode(RULE_ERROR_KIND, atPos, parent);\n");
            sb.append("        cst.endNode(errIdx, atPos);\n");
            sb.append("        cst.setFlag(errIdx, CstArray.FLAG_ERROR);\n");
            sb.append("        reportFailure(false, atPos);\n");
            sb.append("        pos = tokens.nextNonTrivia(atPos + 1);\n");
            sb.append("    }\n\n");
            // 0.7.4 — the one place a parse diagnostic is built (issue #47). Its site is the furthest
            // failure when that lies beyond `reached`, the first unconsumed token; offset, length,
            // expected and found are all read from that one token. Sites strictly advance: an
            // attempt that fails no further than an already reported token is a consequence of
            // recovery restarting inside the same mistake, and is not a second mistake.
            sb.append("    private void reportFailure(boolean startFailed, int reached) {\n");
            sb.append("        boolean beyond = errorTok > reached;\n");
            sb.append("        int tok = beyond ? errorTok : reached;\n");
            sb.append("        if (tok <= lastReportedTok || diagnostics.size() >= maxDiagnostics) return;\n");
            sb.append("        lastReportedTok = tok;\n");
            sb.append("        boolean atEnd = tok >= tokens.count();\n");
            sb.append("        int offset = atEnd ? tokens.input().length() : tokens.startAt(tok);\n");
            sb.append("        int length = atEnd ? 1 : Math.max(1, tokens.endAt(tok) - offset);\n");
            sb.append("        String foundText = atEnd ? \"<end-of-input>\" : String.valueOf(tokens.textAt(tok));\n");
            sb.append("        if (startFailed || beyond) {\n");
            sb.append("            diagnostics.add(Diagnostic.error(offset, length, \"syntax error\",\n");
            sb.append("                expected != null ? expected : \"valid input\", foundText));\n");
            sb.append("        } else {\n");
            sb.append("            diagnostics.add(Diagnostic.error(offset, length,\n");
            sb.append("                \"trailing input not consumed\", \"end of input\", foundText));\n");
            sb.append("        }\n");
            sb.append("    }\n\n");
            // Helpers used by the recovery loop. nextSyncToken walks forward from
            // {@code from} through content tokens (skipping trivia) returning the
            // index of the first sync-set token, or tokens.count() at EOF.
            sb.append("    private int nextSyncToken(int from) {\n");
            sb.append("        int[] sync = syncForRule(lastFailedRuleKind);\n");
            sb.append("        int i = from;\n");
            sb.append("        int n = tokens.count();\n");
            sb.append("        while (i < n) {\n");
            sb.append("            if (tokens.isTrivia(i)) { i++; continue; }\n");
            sb.append("            if (java.util.Arrays.binarySearch(sync, tokens.kindAt(i)) >= 0) {\n");
            sb.append("                return i;\n");
            sb.append("            }\n");
            sb.append("            i++;\n");
            sb.append("        }\n");
            sb.append("        return n;\n");
            sb.append("    }\n\n");
            // 0.6.1 — Item B — pick the SYNC array tied to the rule kind at the
            // deepest failure. Falls back to DEFAULT_SYNC if no rule-specific
            // sync set exists (the common case — most grammars use DEFAULT_SYNC
            // only). The switch is omitted entirely when perRuleSync is empty.
            sb.append("    private int[] syncForRule(int ruleKind) {\n");
            if (!perRuleSync.isEmpty()) {
                sb.append("        switch (ruleKind) {\n");
                for (var ruleName : perRuleSync.keySet()) {
                    sb.append("            case RULE_")
                      .append(ruleName)
                      .append("_KIND: return SYNC_")
                      .append(sanitize(ruleName))
                      .append(";\n");
                }

                sb.append("            default: return DEFAULT_SYNC;\n");
                sb.append("        }\n");
            } else {
                sb.append("        return DEFAULT_SYNC;\n");
            }

            sb.append("    }\n\n");
            // Token-advance helper: skips trivia after consuming a token.
            sb.append("    private void advance() {\n");
            sb.append("        pos = tokens.nextNonTrivia(pos + 1);\n");
            sb.append("    }\n\n");
            // Lookahead helper: kind at pos, or -1 at end-of-stream.
            sb.append("    private int peek() {\n");
            sb.append("        return pos < tokens.count() ? tokens.kindAt(pos) : -1;\n");
            sb.append("    }\n\n");
            // Phase 0.6.0-perf — record the furthest-failure point and return
            // false. PEG convention: track the most-distant failure offset since
            // alternatives explored beyond an earlier failure usually yield more
            // useful diagnostics. Replaces the old throwing error() helper.
            sb.append("    private boolean fail(String expectedText, int ruleKind) {\n");
            sb.append("        if (pos >= errorTok) {\n");
            sb.append("            errorTok = pos;\n");
            sb.append("            expected = expectedText;\n");
            sb.append("            lastFailedRuleKind = ruleKind;\n");
            sb.append("        }\n");
            sb.append("        return false;\n");
            sb.append("    }\n\n");
            // Per-rule methods.
            for (var i = 0; i < parserRules.size(); i++) {
                sb.append(bodies.get(i));
                sb.append("\n");
            }

            sb.append("}\n");

            return Result.success(new GeneratedParser(packageName, className, sb.toString()));
        }

        /**
         * Token kinds that MUST appear first for {@code expr} to match, or {@link Option#none()}
         * when that cannot be determined conservatively.
         *
         * <p>Used to emit a first-token guard ahead of {@code beginNode}. Profiling the selfhost
         * fixture put 37.6% of samples inside {@code CstArrayBuilder}, and the single largest
         * contributor was {@code parseAnnotation}: {@code Annotation*} appears in Type, Param,
         * ClassMember, Dims, TypeArg and the pattern rules, so on the overwhelmingly common
         * no-annotation case every one of those sites allocated a CST node, tried {@code '@'},
         * failed, and truncated.
         *
         * <p>Deliberately conservative — anything not provably literal-rooted returns none and
         * simply gets no guard. In particular a {@link Expression.Reference} always bails: a
         * referenced rule may carry an identifier fallback for contextual keywords, and
         * narrowing its first set here would reject valid input.
         */
        private Option<java.util.Set<Integer>> mandatoryFirstKinds(Expression expr) {
            return switch (expr) {
                case Expression.Literal lit -> {
                    var kind = kinds.inlineLiteralToKind().get(DfaBuilder.inlineLiteralKey(lit.text(),
                                                                                           lit.caseInsensitive()));

                    yield kind == null
                          ? Option.none()
                          : Option.some(java.util.Set.of(kind));
                }
                case Expression.Group g -> mandatoryFirstKinds(g.expression());
                case Expression.TokenBoundary t -> mandatoryFirstKinds(t.expression());
                case Expression.Ignore i -> mandatoryFirstKinds(i.expression());
                case Expression.OneOrMore o -> mandatoryFirstKinds(o.expression());
                case Expression.Sequence seq -> {
                    // Skip leading zero-width elements; the first CONSUMING element decides.
                    for (var element : seq.elements()) {
                        if (element instanceof Expression.Not || element instanceof Expression.And || element instanceof Expression.Cut) {
                            continue;
                        }

                        yield mandatoryFirstKinds(element);
                    }

                    yield Option.none();
                }
                case Expression.Choice choice -> {
                    var union = new java.util.LinkedHashSet<Integer>();

                    for (var alt : choice.alternatives()) {
                        var altKinds = mandatoryFirstKinds(alt).or((java.util.Set<Integer>) null);

                        if (altKinds == null) {
                            yield Option.none();
                        }

                        union.addAll(altKinds);
                    }

                    yield union.isEmpty()
                          ? Option.none()
                          : Option.some(union);
                }
                default -> Option.none();
            };
        }

        private Result<String> renderRuleBody(Rule rule) {
            var sb = new StringBuilder(512);
            // Phase 0.6.0-perf — rule methods return boolean. The CST node is
            // opened up-front; on failure the saved state is restored (which
            // truncates the CST back, dropping {@code self} as well). Callers
            // do not need the node index, only success/failure.
            sb.append("    private boolean parse").append(rule.name()).append("(int parent) {\n");
            // pos at entry must be a non-trivia token (callers ensure this; constructor
            // also seeds pos that way). The first-token of the new node is the current
            // pos. If the rule body matches zero tokens, lastToken stays = firstToken
            // (degenerate), which the builder accepts.
            var ruleKindForGuard = classification.kinds().getOrDefault(rule.name(), RuleKind.PARSER);
            // First-token guard, emitted BEFORE beginNode so a rule that cannot possibly match
            // costs a single peek() instead of a node allocation plus a truncate. Restricted to
            // PARSER rules: a MIXED rule may match at char level, where peek() is not decisive.
            if (ruleKindForGuard == RuleKind.PARSER) {
                mandatoryFirstKinds(rule.expression()).onPresent(firstKinds -> {
                    var guard = new StringBuilder();

                    for (var kind : firstKinds) {
                        usedTokenKinds.add(kind);
                        guard.append(guard.isEmpty()
                                     ? ""
                                     : " && ")
                             .append("peek() != KIND_")
                             .append(sanitize(kinds.kindNameTable() [kind]));
                    }

                    sb.append("        if (")
                      .append(guard)
                      .append(") { fail(\"")
                      .append(escapeJavaString(rule.name()))
                      .append("\", RULE_")
                      .append(rule.name())
                      .append("_KIND); return false; }\n");
                });
            }

            var memoised = memoRules.contains(rule.name()) && ruleKindForGuard == RuleKind.PARSER;
            // Memo replay — if this rule already succeeded at this exact token position
            // and its subtree was salvaged by a backtrack, splice the copy in and skip
            // the re-parse. See CstArrayBuilder.memoTryReplay for the mechanism.
            if (memoised) {
                sb.append("        int memoEnd = cst.memoTryReplay(RULE_")
                  .append(rule.name())
                  .append("_KIND, pos, parent, discardedReach);\n");
                emitMemoisedCall(sb, rule.name());
            }

            sb.append("        int firstTok = pos;\n");
            sb.append("        int savedPos = pos;\n");
            sb.append("        int savedNodes = cst.currentNodeCount();\n");
            sb.append("        int self = cst.beginNode(RULE_")
              .append(rule.name())
              .append("_KIND, firstTok, parent, discardedReach);\n");
            var ruleKind = classification.kinds().getOrDefault(rule.name(), RuleKind.PARSER);
            var ctx = new EmitContext(rule.name(), 1, sb, ruleKind);
            var bodyResult = emitExpression(rule.expression(), ctx);

            if (!bodyResult.isSuccess()) {
                return bodyResult.map(__ -> "");
            }
            // lastToken = pos - 1 if any token consumed, else firstTok (zero-width match).
            sb.append("        int lastTok = pos > firstTok ? pos - 1 : firstTok;\n");
            sb.append("        if (lastTok >= tokens.count()) lastTok = tokens.count() - 1;\n");
            sb.append("        if (lastTok < firstTok) lastTok = firstTok;\n");
            sb.append("        cst.endNode(self, lastTok);\n");
            sb.append("        return true;\n");
            sb.append("    }\n");

            return Result.success(sb.toString());
        }

        /**
         * Close the memoised rule's entry method and open its body method. Replaying a subtree skips the
         * parse that recorded failures inside it, so the memo carries the furthest one: without it, a
         * mistake first met inside a negative lookahead (which discards failures) would be reported
         * somewhere else with {@code %memo} than without.
         */
        private static void emitMemoisedCall(StringBuilder sb, String ruleName) {
            sb.append("        if (memoEnd >= 0) {\n");
            sb.append("            pos = memoEnd;\n");
            sb.append("            if (memoErrorTok >= 0 && memoErrorTok >= errorTok) {\n");
            sb.append("                errorTok = memoErrorTok;\n");
            sb.append("                expected = memoExpected;\n");
            sb.append("                lastFailedRuleKind = memoFailedRuleKind;\n");
            sb.append("            }\n");
            sb.append("            return true;\n");
            sb.append("        }\n");
            sb.append("        int memoPos = pos;\n");
            sb.append("        int memoNodes = cst.currentNodeCount();\n");
            sb.append("        int outerErrorTok = errorTok;\n");
            sb.append("        String outerExpected = expected;\n");
            sb.append("        int outerFailedRuleKind = lastFailedRuleKind;\n");
            sb.append("        errorTok = -1;\n");
            sb.append("        boolean matched = parse").append(ruleName).append("$body(parent);\n");
            sb.append("        if (matched) {\n");
            sb.append("            cst.memoArm(RULE_").append(ruleName).append("_KIND, memoPos, pos, memoNodes);\n");
            sb.append("            memoErrorTok = errorTok;\n");
            sb.append("            memoExpected = expected;\n");
            sb.append("            memoFailedRuleKind = lastFailedRuleKind;\n");
            sb.append("        }\n");
            sb.append("        if (errorTok < outerErrorTok) {\n");
            sb.append("            errorTok = outerErrorTok;\n");
            sb.append("            expected = outerExpected;\n");
            sb.append("            lastFailedRuleKind = outerFailedRuleKind;\n");
            sb.append("        }\n");
            sb.append("        return matched;\n");
            sb.append("    }\n");
            sb.append("    private boolean parse").append(ruleName).append("$body(int parent) {\n");
        }

        /**
         * Emit code for one expression node into {@code ctx.sb}. The emitted code
         * advances {@code pos} on match; on a mandatory-leaf failure it calls
         * {@code fail("...")} (which records the furthest-failure context) and
         * then dispatches {@code ctx.failAction} — typically {@code break;} to
         * exit the immediately-enclosing {@code do { ... } while (false)} body,
         * or {@code pos = savedPos; cst.truncate(savedNodes); return false;} at
         * the rule-body root.
         */
        private Result<Unit> emitExpression(Expression expr, EmitContext ctx) {
            return switch (expr) {
                case Expression.Reference ref -> emitReference(ref, ctx);
                case Expression.Literal lit -> emitLiteral(lit, ctx);
                case Expression.Sequence seq -> emitSequence(seq, ctx);
                case Expression.Choice ch -> emitChoice(ch, ctx);
                case Expression.ZeroOrMore zom -> emitZeroOrMore(zom.expression(), ctx);
                case Expression.OneOrMore oom -> emitOneOrMore(oom.expression(), ctx);
                case Expression.Optional opt -> emitOptional(opt.expression(), ctx);
                case Expression.Repetition rep -> emitRepetition(rep, ctx);
                case Expression.And a -> emitAndDispatch(a.expression(), ctx);
                case Expression.Not n -> emitNotDispatch(n.expression(), ctx);
                case Expression.TokenBoundary tb -> emitExpression(tb.expression(), ctx);
                case Expression.Ignore ig -> emitExpression(ig.expression(), ctx);
                case Expression.Capture cap -> emitCapture(cap, ctx);
                case Expression.CaptureScope cs -> emitCaptureScope(cs, ctx);
                case Expression.Group g -> emitExpression(g.expression(), ctx);
                case Expression.Cut __ -> emitCut(ctx);
                case Expression.Any __ -> emitAnyToken(ctx);
                case Expression.CharClass cc -> emitCharClassDispatch(cc, ctx);
                case Expression.BackReference br -> emitBackReference(br, ctx);
                case Expression.Dictionary __ -> emitParseTimeNoop(ctx, "Dictionary (Phase B.3 no-op)");
            };
        }

        /**
         * 0.6.1 — Item E. {@code &(char-level)} and {@code !(char-level)}
         * predicates inside MIXED rules stay no-op even with the char-level
         * fallback enabled. Rationale: in real grammars these are word-boundary
         * guards (e.g. {@code 'var' ![a-zA-Z0-9_$]}) used to forbid char-by-char
         * extension of a keyword. In tokens-first parsing the lexer ALREADY
         * enforces token boundaries (the {@code var} token cannot include
         * trailing identifier chars), so re-activating these predicates as
         * token-level probes would mis-fire on the very next token (an
         * unrelated identifier) and break the parse. The CharClass / Any
         * fallback below remains active for genuine char-level consumption.
         */
        private Result<Unit> emitAndDispatch(Expression inner, EmitContext ctx) {
            if (isCharLevelOnly(inner)) {
                return emitParseTimeNoop(ctx, "and-predicate over char-level expression — handled by lexer");
            }

            return emitAnd(inner, ctx);
        }

        /**
         * 0.6.1 — Item E. Negated counterpart of {@link #emitAndDispatch}; see
         * its javadoc for why MIXED rules keep this as a no-op.
         */
        private Result<Unit> emitNotDispatch(Expression inner, EmitContext ctx) {
            if (isCharLevelOnly(inner)) {
                return emitParseTimeNoop(ctx, "not-predicate over char-level expression — handled by lexer");
            }

            return emitNot(inner, ctx);
        }

        /**
         * 0.6.1 — Item E. A bare CharClass inside a MIXED rule consumes one
         * token if its first character is in the class; outside MIXED rules
         * it stays a parse-time no-op.
         */
        private Result<Unit> emitCharClassDispatch(Expression.CharClass cc, EmitContext ctx) {
            if (ctx.isMixed()) {
                return emitCharClassToken(cc, ctx);
            }

            return emitParseTimeNoop(ctx,
                                     "char-class " + cc.pattern()
                                    + " inside parser rule — handled by lexer (Phase B.3 no-op)");
        }

        /**
         * 0.6.1 — Item E. Token-level proxy for a {@link Expression.CharClass}
         * inside a MIXED rule. Peeks the first byte of the current token's
         * source text and consumes one token if it satisfies the class
         * membership. The membership test is generated inline as an OR-chain
         * over ASCII ranges/single chars; for negated classes, non-ASCII
         * characters (code unit ≥ 256) are accepted (mirrors the DFA's
         * non-ASCII transition slot in {@link org.pragmatica.peg.lexer.Dfa}).
         * Case-insensitive ranges are expanded at codegen time.
         */
        private Result<Unit> emitCharClassToken(Expression.CharClass cc, EmitContext ctx) {
            var membership = renderCharClassMembership(cc, "__c");
            var indent = indent(ctx.depth);

            ctx.sb.append(indent)
                  .append("if (pos >= tokens.count()) { fail(\"")
                  .append(escapeJavaString("[" + cc.pattern() + "]"))
                  .append("\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" }\n");
            ctx.sb.append(indent).append("{ int __off = tokens.startAt(pos);\n");
            ctx.sb.append(indent)
                  .append("  int __c = __off < tokens.input().length() ? tokens.input().charAt(__off) : -1;\n");
            ctx.sb.append(indent)
                  .append("  if (!(")
                  .append(membership)
                  .append(")) { fail(\"")
                  .append(escapeJavaString("[" + cc.pattern() + "]"))
                  .append("\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" } }\n");
            ctx.sb.append(indent).append("advance();\n");

            return Result.unitResult();
        }

        /**
         * 0.6.1 — Item E. Compile a {@link Expression.CharClass} into a Java
         * boolean expression that tests whether {@code varName} is in the class.
         * Mirrors {@code DfaBuilder.parseCharClassPattern} but emits inline
         * Java code instead of a {@link java.util.BitSet}.
         */
        private static String renderCharClassMembership(Expression.CharClass cc, String varName) {
            var ranges = parseCharClassRanges(cc.pattern(), cc.caseInsensitive());
            var sb = new StringBuilder();

            sb.append('(');
            // For negated classes, accept non-ASCII (code unit ≥ 256) as the DFA
            // does via its non-ASCII transition slot.
            if (cc.negated()) {
                sb.append(varName).append(" >= 256 || (");
                sb.append(varName).append(" >= 0 && !(");
                appendRangeOrChain(sb, ranges, varName);
                sb.append("))");
            } else {
                sb.append(varName).append(" >= 0 && (");
                appendRangeOrChain(sb, ranges, varName);
                sb.append(')');
            }

            sb.append(')');

            return sb.toString();
        }

        /** Emits an OR-chain over a list of {@code [lo,hi]} char ranges. */
        private static void appendRangeOrChain(StringBuilder sb, int[][] ranges, String varName) {
            if (ranges.length == 0) {
                sb.append("false");

                return;
            }

            for (int i = 0; i < ranges.length; i++) {
                if (i > 0) {
                    sb.append(" || ");
                }

                int lo = ranges[i][0];
                int hi = ranges[i][1];

                if (lo == hi) {
                    sb.append(varName).append(" == ").append(lo);
                } else {
                    sb.append('(')
                      .append(varName)
                      .append(" >= ")
                      .append(lo)
                      .append(" && ")
                      .append(varName)
                      .append(" <= ")
                      .append(hi)
                      .append(')');
                }
            }
        }

        /**
         * 0.6.1 — Item E. Parse a char-class pattern string (the body inside
         * {@code [...]}) into a list of {@code [lo,hi]} ranges, expanding
         * case-insensitive letters. Mirrors {@code DfaBuilder.parseCharClassPattern}.
         */
        private static int[][] parseCharClassRanges(String pattern, boolean caseInsensitive) {
            var out = new java.util.ArrayList<int[]>();
            int i = 0;
            int n = pattern.length();

            while (i < n) {
                char c1 = pattern.charAt(i);
                int firstChar;
                int afterFirst;

                if (c1 == '\\' && i + 1 < n) {
                    firstChar = decodeCharClassEscape(pattern.charAt(i + 1));
                    afterFirst = i + 2;
                } else {
                    firstChar = c1;
                    afterFirst = i + 1;
                }

                if (afterFirst < n && pattern.charAt(afterFirst) == '-' && afterFirst + 1 < n) {
                    int rangeEndStart = afterFirst + 1;
                    char endChar = pattern.charAt(rangeEndStart);
                    int endDecoded;
                    int advance;

                    if (endChar == '\\' && rangeEndStart + 1 < n) {
                        endDecoded = decodeCharClassEscape(pattern.charAt(rangeEndStart + 1));
                        advance = (rangeEndStart + 2) - i;
                    } else {
                        endDecoded = endChar;
                        advance = (rangeEndStart + 1) - i;
                    }

                    int lo = Math.min(firstChar, endDecoded);
                    int hi = Math.max(firstChar, endDecoded);

                    out.add(new int[]{lo, hi});
                    if (caseInsensitive) {
                        addCaseInsensitiveRange(out, lo, hi);
                    }

                    i += advance;
                } else {
                    out.add(new int[]{firstChar, firstChar});
                    if (caseInsensitive && isAsciiLetter(firstChar)) {
                        int lower = Character.toLowerCase((char) firstChar);
                        int upper = Character.toUpperCase((char) firstChar);

                        if (lower != firstChar) {
                            out.add(new int[]{lower, lower});
                        }

                        if (upper != firstChar) {
                            out.add(new int[]{upper, upper});
                        }
                    }

                    i = afterFirst;
                }
            }

            return out.toArray(new int[0][]);
        }

        private static int decodeCharClassEscape(char esc) {
            return switch (esc) {
                case 'n' -> '\n';
                case 'r' -> '\r';
                case 't' -> '\t';
                case '0' -> '\0';
                case 'f' -> '\f';
                case 'b' -> '\b';
                default -> esc;
            };
        }

        private static boolean isAsciiLetter(int c) {
            return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
        }

        private static void addCaseInsensitiveRange(java.util.ArrayList<int[]> out, int lo, int hi) {
            // For any range, also include the corresponding upper- and
            // lower-case sub-ranges. Simple approach: walk the range and add
            // single-char alternates for letters.
            for (int c = Math.max(lo, 0); c <= Math.min(hi, 127); c++) {
                if (isAsciiLetter(c)) {
                    int lower = Character.toLowerCase((char) c);
                    int upper = Character.toUpperCase((char) c);

                    if (lower != c) {
                        out.add(new int[]{lower, lower});
                    }

                    if (upper != c) {
                        out.add(new int[]{upper, upper});
                    }
                }
            }
        }

        private Result<Unit> emitReference(Expression.Reference ref, EmitContext ctx) {
            var referenced = ruleMap.get(ref.ruleName());

            if (referenced == null) {
                return new ParserGenerationError.UnknownReference(ctx.ruleName, ref.ruleName()).result();
            }

            var refKind = classification.kinds().get(ref.ruleName());

            if (refKind == RuleKind.PARSER || refKind == RuleKind.MIXED) {
                // Phase B.5 — a MIXED rule whose body simplifies to literals is also
                // aliased. Prefer the alias path (one token of any matching kind) over
                // recursing into a parser method that would emit char-level no-ops.
                var aliasKindsForMixed = kinds.ruleNameToAliasKinds().get(ref.ruleName());

                if (aliasKindsForMixed != null && aliasKindsForMixed.length > 0) {
                    emitAliasMatch(ref.ruleName(), aliasKindsForMixed, ctx);

                    return Result.unitResult();
                }

                ctx.sb.append(indent(ctx.depth))
                      .append("if (!parse")
                      .append(ref.ruleName())
                      .append("(self)) { ")
                      .append(ctx.failAction)
                      .append(" }\n");

                return Result.unitResult();
            }
            // Phase B.5 — LEXER rule that aliases to a set of inline literals.
            // Accept any of the alias kinds; no separate DFA accept state exists.
            var aliasKinds = kinds.ruleNameToAliasKinds().get(ref.ruleName());

            if (aliasKinds != null && aliasKinds.length > 0) {
                emitAliasMatch(ref.ruleName(), aliasKinds, ctx);

                return Result.unitResult();
            }
            // 0.6.2 — LEXER rule expanded inline as a multi-token match. The rule
            // (e.g. {@code LShift <- '<' '<' !'='}) has no single DFA token kind;
            // instead match each constituent single-char inline-literal kind as
            // an adjacent token (byte-contiguous, so {@code < <} with trivia in
            // between does NOT match) and verify the trailing negative lookahead.
            var expansion = kinds.inlineExpansions().get(ref.ruleName());

            if (expansion != null) {
                emitInlineExpansion(ref.ruleName(), expansion, ctx);

                return Result.unitResult();
            }
            // LEXER reference — consume one token of the matching kind.
            var kind = kinds.ruleNameToKind().get(ref.ruleName());

            if (kind == null) {
                // Rule was demoted to LEXER but DFA didn't pick it up (e.g. skipped).
                // Fall back to ANY_CHAR or report.
                return new ParserGenerationError.UnknownReference(ctx.ruleName, ref.ruleName()).result();
            }
            // 0.6.2 — loud guard. The rule has a live kind but no alias and no
            // inline expansion, and the DFA builder skipped it: the lexer cannot
            // produce this kind, so a {@code peek() != KIND_X} match here would
            // always fail. Reject generation naming both rules.
            var skipReason = skippedReasons.get(ref.ruleName());

            if (skipReason != null) {
                return new ParserGenerationError.SkippedRuleReferenced(ctx.ruleName, ref.ruleName(), skipReason).result();
            }

            usedTokenKinds.add(kind);
            // Phase 0.6.0 — identifier fallback. If the referenced rule is a
            // skip-prefix rule (e.g. {@code Identifier <- !Keyword [a-zA-Z_$]...}),
            // accept either its dedicated kind OR any identifier-shaped inline
            // literal / *KW kind that is NOT in the hard-keyword set. This
            // recovers the 0.5.x behavior where contextual keywords (record,
            // sealed, module, open, etc.) fall through to Identifier via PEG
            // ordered choice.
            var fallback = kinds.identifierFallbackKinds().get(ref.ruleName());

            if (fallback != null && fallback.length > 0) {
                emitIdentifierFallback(ref.ruleName(), kind, fallback, ctx);

                return Result.unitResult();
            }

            var kindConst = "KIND_" + sanitize(kinds.kindNameTable() [kind]);

            ctx.sb.append(indent(ctx.depth))
                  .append("if (peek() != ")
                  .append(kindConst)
                  .append(") { fail(\"")
                  .append(escapeJavaString(ref.ruleName()))
                  .append("\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" }\n");
            ctx.sb.append(indent(ctx.depth)).append("advance();\n");

            return Result.unitResult();
        }

        /**
         * 0.6.2 — emit a multi-token inline expansion for a LEXER rule of shape
         * {@code literal+ !literal?} (e.g. {@code LShift <- '<' '<' !'='}). The
         * rule has no fused DFA token; instead each constituent single-char
         * inline-literal kind is matched as a separate token. Consecutive
         * positive literals must be byte-adjacent (the previous token's end
         * offset equals the next token's start offset) so that {@code < <} with
         * intervening trivia does NOT match as {@code <<}. After the positive
         * literals, an optional negative-lookahead literal kind is verified: the
         * current (non-trivia) token must NOT be that kind. On any mismatch the
         * generated code calls {@code fail(...)} and dispatches {@code ctx.failAction}.
         */
        private void emitInlineExpansion(String ruleName, DfaBuilder.InlineExpansion expansion, EmitContext ctx) {
            var indent = indent(ctx.depth);
            var literalKinds = expansion.literalKinds();

            for (var k : literalKinds) {
                usedTokenKinds.add(k);
            }

            for (var k : expansion.negLookaheadKinds()) {
                usedTokenKinds.add(k);
            }

            var failTag = escapeJavaString(ruleName);
            var ruleKind = ruleKindConst(ctx);
            var prevVar = "__ie_prev_" + ctx.nextLabelId();

            ctx.sb.append(indent).append("int ").append(prevVar).append(" = -1;\n");
            for (int i = 0; i < literalKinds.length; i++) {
                var kindConst = "KIND_" + sanitize(kinds.kindNameTable() [literalKinds[i]]);

                if (i == 0) {
                    ctx.sb.append(indent)
                          .append("if (peek() != ")
                          .append(kindConst)
                          .append(") { fail(\"")
                          .append(failTag)
                          .append("\", ")
                          .append(ruleKind)
                          .append("); ")
                          .append(ctx.failAction)
                          .append(" }\n");
                } else {
                    // Adjacency: the previously consumed (non-trivia) token must be
                    // byte-contiguous with the current one — no trivia, no gap — to
                    // count as a fused multi-char operator. {@code < <} (spaced) has
                    // an intervening whitespace token and therefore does NOT match.
                    ctx.sb.append(indent)
                          .append("if (peek() != ")
                          .append(kindConst)
                          .append(" || ")
                          .append(prevVar)
                          .append(" < 0 || tokens.endAt(")
                          .append(prevVar)
                          .append(") != tokens.startAt(pos)")
                          .append(") { fail(\"")
                          .append(failTag)
                          .append("\", ")
                          .append(ruleKind)
                          .append("); ")
                          .append(ctx.failAction)
                          .append(" }\n");
                }

                ctx.sb.append(indent).append(prevVar).append(" = pos;\n");
                ctx.sb.append(indent).append("advance();\n");
            }

            for (var negKind : expansion.negLookaheadKinds()) {
                var negConst = "KIND_" + sanitize(kinds.kindNameTable() [negKind]);
                // Negative lookahead: the next non-trivia token must not be the
                // guarded kind while byte-adjacent to the last consumed token. A
                // non-adjacent token of that kind is a separate operator and does
                // not violate the lookahead.
                ctx.sb.append(indent)
                      .append("if (peek() == ")
                      .append(negConst)
                      .append(" && ")
                      .append(prevVar)
                      .append(" >= 0 && tokens.endAt(")
                      .append(prevVar)
                      .append(") == tokens.startAt(pos)")
                      .append(") { fail(\"")
                      .append(failTag)
                      .append("\", ")
                      .append(ruleKind)
                      .append("); ")
                      .append(ctx.failAction)
                      .append(" }\n");
            }
        }

        /**
         * 0.6.1 — Item B — the RULE_<ctx.ruleName>_KIND constant string, used as
         * the rule-kind argument to emitted {@code fail(..., kind)} calls so the
         * generated parser can route to the correct {@code SYNC_<RuleName>} array
         * at recovery time.
         */
        private static String ruleKindConst(EmitContext ctx) {
            return "RULE_" + ctx.ruleName + "_KIND";
        }

        /**
         * Phase 0.6.0 — emit a guard that accepts the identifier's dedicated kind
         * OR any of the fallback kinds (contextual keywords / non-hard-keyword
         * inline literals). For small fallback sets the check is inlined as a
         * short OR-chain; larger sets use {@code Arrays.binarySearch} against a
         * sorted constant array {@code IDFALL_<RuleName>}.
         */
        private void emitIdentifierFallback(String ruleName, int idKind, int[] fallback, EmitContext ctx) {
            for (var k : fallback) {
                usedTokenKinds.add(k);
            }

            var indent = indent(ctx.depth);
            var idKindConst = "KIND_" + sanitize(kinds.kindNameTable() [idKind]);
            // The id rule's own kind plus each fallback kind. For ≤4 total
            // alternatives we emit linear OR; otherwise binary search.
            int total = 1 + fallback.length;

            if (total <= 4) {
                var buf = new StringBuilder();

                buf.append(indent).append("{ int __k = peek(); if (__k != ").append(idKindConst);
                for (var k : fallback) {
                    buf.append(" && __k != KIND_").append(sanitize(kinds.kindNameTable() [k]));
                }

                buf.append(") { fail(\"")
                   .append(escapeJavaString(ruleName))
                   .append("\", ")
                   .append(ruleKindConst(ctx))
                   .append("); ")
                   .append(ctx.failAction)
                   .append(" } }\n");
                ctx.sb.append(buf);
            } else {
                idFallbackArrays.put(ruleName, mergeAndSort(idKind, fallback));
                ctx.sb.append(indent)
                      .append("if (java.util.Arrays.binarySearch(IDFALL_")
                      .append(sanitize(ruleName))
                      .append(", peek()) < 0) { fail(\"")
                      .append(escapeJavaString(ruleName))
                      .append("\", ")
                      .append(ruleKindConst(ctx))
                      .append("); ")
                      .append(ctx.failAction)
                      .append(" }\n");
            }

            ctx.sb.append(indent).append("advance();\n");
        }

        /** Merge {@code idKind} into the sorted {@code fallback} array and re-sort. */
        private static int[] mergeAndSort(int idKind, int[] fallback) {
            var merged = new int[fallback.length + 1];

            System.arraycopy(fallback, 0, merged, 0, fallback.length);
            merged[fallback.length] = idKind;
            java.util.Arrays.sort(merged);
            // Dedupe in-place (idKind might already be present, shouldn't be but
            // be defensive — fallback can't overlap idKind by construction since
            // identifier rules aren't aliased, but be safe).
            int w = 0;

            for (int i = 0; i < merged.length; i++) {
                if (w == 0 || merged[w - 1] != merged[i]) {
                    merged[w++] = merged[i];
                }
            }

            if (w == merged.length) {
                return merged;
            }

            return java.util.Arrays.copyOf(merged, w);
        }

        /**
         * Phase B.5 — emit a guard that accepts any token kind in the alias set.
         * For ≤4 kinds we emit a linear OR-chain (cheap, branch-predictor friendly);
         * for larger sets we emit an {@code Arrays.binarySearch} call against a
         * sorted constant array {@code ALIAS_<RuleName>}.
         */
        private void emitAliasMatch(String ruleName, int[] aliasKinds, EmitContext ctx) {
            for (var k : aliasKinds) {
                usedTokenKinds.add(k);
            }

            var indent = indent(ctx.depth);

            if (aliasKinds.length <= 4) {
                var sb = new StringBuilder();

                sb.append(indent).append("{ int __k = peek(); if (");
                for (int i = 0; i < aliasKinds.length; i++) {
                    if (i > 0) {
                        sb.append(" && ");
                    }

                    sb.append("__k != KIND_").append(sanitize(kinds.kindNameTable() [aliasKinds[i]]));
                }

                sb.append(") { fail(\"")
                  .append(escapeJavaString(ruleName))
                  .append("\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" } }\n");
                ctx.sb.append(sb);
            } else {
                aliasArrays.add(ruleName);
                ctx.sb.append(indent)
                      .append("if (java.util.Arrays.binarySearch(ALIAS_")
                      .append(sanitize(ruleName))
                      .append(", peek()) < 0) { fail(\"")
                      .append(escapeJavaString(ruleName))
                      .append("\", ")
                      .append(ruleKindConst(ctx))
                      .append("); ")
                      .append(ctx.failAction)
                      .append(" }\n");
            }

            ctx.sb.append(indent).append("advance();\n");
        }

        private Result<Unit> emitLiteral(Expression.Literal lit, EmitContext ctx) {
            var key = DfaBuilder.inlineLiteralKey(lit.text(), lit.caseInsensitive());
            var kind = kinds.inlineLiteralToKind().get(key);

            if (kind == null) {
                return new ParserGenerationError.UnknownLiteral(ctx.ruleName, lit.text()).result();
            }

            usedTokenKinds.add(kind);
            var kindConst = "KIND_" + sanitize(kinds.kindNameTable() [kind]);

            ctx.sb.append(indent(ctx.depth))
                  .append("if (peek() != ")
                  .append(kindConst)
                  .append(") { fail(\"'")
                  .append(escapeJavaString(lit.text()))
                  .append("'\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" }\n");
            ctx.sb.append(indent(ctx.depth)).append("advance();\n");

            return Result.unitResult();
        }

        private Result<Unit> emitAnyToken(EmitContext ctx) {
            ctx.sb.append(indent(ctx.depth))
                  .append("if (peek() < 0) { fail(\"<any token>\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" }\n");
            ctx.sb.append(indent(ctx.depth)).append("advance();\n");

            return Result.unitResult();
        }

        private Result<Unit> emitSequence(Expression.Sequence seq, EmitContext ctx) {
            for (var element : seq.elements()) {
                var r = emitExpression(element, ctx);

                if (!r.isSuccess()) {
                    return r;
                }
            }

            return Result.unitResult();
        }

        private Result<Unit> emitChoice(Expression.Choice ch, EmitContext ctx) {
            // Phase 0.6.0-perf — boolean ordered-alternative backtracking. Each
            // alternative runs inside its own do { ... } while (false) loop;
            // leaf failures inside the alt body emit "break;" to exit the loop,
            // at which point we restore saved state and try the next alt. The
            // outer loop short-circuits once any alt has matched.
            //
            // Cut support: each Choice declares a cutHit_<label> flag whose
            // name is propagated into each alternative's emit context. When
            // an Expression.Cut is encountered inside an alternative, the
            // flag is set. After the alternative's do/while, if the alt
            // failed AND the cut was hit, we skip the remaining alternatives
            // and dispatch the parent's failAction (per PEG cut semantics:
            // commit to this alternative; failure here fails the whole Choice).
            var label = "alt_" + ctx.nextLabelId();
            var cutFlag = "cutHit_" + label;

            ctx.sb.append(indent(ctx.depth)).append("// choice: ").append(label).append("\n");
            ctx.sb.append(indent(ctx.depth)).append("{\n");
            var inner = ctx.indented();
            var alternatives = ch.alternatives();

            ctx.sb.append(indent(inner.depth)).append("int savedPos_").append(label).append(" = pos;\n");
            ctx.sb.append(indent(inner.depth))
                  .append("int savedNodes_")
                  .append(label)
                  .append(" = cst.currentNodeCount();\n");
            ctx.sb.append(indent(inner.depth)).append("boolean matched_").append(label).append(" = false;\n");
            ctx.sb.append(indent(inner.depth)).append("boolean ").append(cutFlag).append(" = false;\n");
            for (var i = 0; i < alternatives.size(); i++) {
                ctx.sb.append(indent(inner.depth))
                      .append("if (!matched_")
                      .append(label)
                      .append(" && !")
                      .append(cutFlag)
                      .append(") {\n");
                var altCtx = inner.indented();

                ctx.sb.append(indent(altCtx.depth)).append("do {\n");
                var altBody = altCtx.indentedWithFailAction(EmitContext.BREAK_FAIL_ACTION).withCutFlag(cutFlag);
                var r = emitExpression(alternatives.get(i), altBody);

                if (!r.isSuccess()) {
                    return r;
                }

                ctx.sb.append(indent(altBody.depth)).append("matched_").append(label).append(" = true;\n");
                ctx.sb.append(indent(altCtx.depth)).append("} while (false);\n");
                ctx.sb.append(indent(altCtx.depth)).append("if (!matched_").append(label).append(") {\n");
                ctx.sb.append(indent(altCtx.depth + 1))
                      .append("if (pos >= discardedReach) discardedReach = pos + 1; pos = savedPos_")
                      .append(label)
                      .append(";\n");
                ctx.sb.append(indent(altCtx.depth + 1)).append("cst.truncate(savedNodes_").append(label).append(");\n");
                ctx.sb.append(indent(altCtx.depth)).append("}\n");
                ctx.sb.append(indent(inner.depth)).append("}\n");
            }
            // All alternatives failed — record a furthest-failure entry then
            // dispatch the parent's failAction (e.g. "break;" for nested
            // contexts, or "return false;" for the rule body). fail() already
            // tracks furthest failure across nested calls. Also fires when
            // cut was hit but the committed alternative failed.
            ctx.sb.append(indent(inner.depth))
                  .append("if (!matched_")
                  .append(label)
                  .append(") { fail(\"<choice>\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" }\n");
            ctx.sb.append(indent(ctx.depth)).append("}\n");

            return Result.unitResult();
        }

        /**
         * Emit code for the Cut operator. Cut commits the parser to the current
         * Choice alternative: subsequent failures in this alternative cause the
         * enclosing Choice to fail, rather than backtracking to try the next
         * alternative. We implement this by setting the enclosing Choice's
         * cutFlag to true; emitChoice's per-alternative gate then short-circuits
         * the remaining alternatives.
         *
         * <p>Outside any Choice (no cutFlag in scope), Cut is a no-op — there's
         * no alternation to suppress. This matches the spec's "enclosing Choice"
         * scoping and is consistent with PEG convention.
         */
        private Result<Unit> emitCut(EmitContext ctx) {
            if (ctx.cutFlag != null) {
                ctx.sb.append(indent(ctx.depth)).append(ctx.cutFlag).append(" = true;\n");
            } else {
                ctx.sb.append(indent(ctx.depth)).append("// cut: no enclosing Choice — no-op\n");
            }

            return Result.unitResult();
        }

        private Result<Unit> emitZeroOrMore(Expression inner, EmitContext ctx) {
            // Phase 0.6.0-perf — boolean iteration. Each attempt runs in its own
            // do { ... } while (false) loop; on inner failure we restore saved
            // state and break the outer "while (true)" loop. Successful iteration
            // is signalled by setting an "iterOk_*" flag before the do/while exit;
            // a zero-width successful match also breaks (else infinite loop).
            var label = "rep_" + ctx.nextLabelId();

            ctx.sb.append(indent(ctx.depth)).append("// zero-or-more: ").append(label).append("\n");
            ctx.sb.append(indent(ctx.depth)).append("while (true) {\n");
            var body = ctx.indented();

            ctx.sb.append(indent(body.depth)).append("int savedPos_").append(label).append(" = pos;\n");
            ctx.sb.append(indent(body.depth))
                  .append("int savedNodes_")
                  .append(label)
                  .append(" = cst.currentNodeCount();\n");
            ctx.sb.append(indent(body.depth)).append("boolean iterOk_").append(label).append(" = false;\n");
            ctx.sb.append(indent(body.depth)).append("do {\n");
            var inner2 = body.indentedWithFailAction(EmitContext.BREAK_FAIL_ACTION);
            var r = emitExpression(inner, inner2);

            if (!r.isSuccess()) {
                return r;
            }

            ctx.sb.append(indent(inner2.depth)).append("iterOk_").append(label).append(" = true;\n");
            ctx.sb.append(indent(body.depth)).append("} while (false);\n");
            ctx.sb.append(indent(body.depth)).append("if (!iterOk_").append(label).append(") {\n");
            ctx.sb.append(indent(inner2.depth))
                  .append("if (pos >= discardedReach) discardedReach = pos + 1; pos = savedPos_")
                  .append(label)
                  .append(";\n");
            ctx.sb.append(indent(inner2.depth)).append("cst.truncate(savedNodes_").append(label).append(");\n");
            ctx.sb.append(indent(inner2.depth)).append("break;\n");
            ctx.sb.append(indent(body.depth)).append("}\n");
            ctx.sb.append(indent(body.depth))
                  .append("if (pos == savedPos_")
                  .append(label)
                  .append(") break; // guard against infinite loops on zero-width matches\n");
            ctx.sb.append(indent(ctx.depth)).append("}\n");

            return Result.unitResult();
        }

        private Result<Unit> emitOneOrMore(Expression inner, EmitContext ctx) {
            // One mandatory iteration, then zero-or-more.
            var r = emitExpression(inner, ctx);

            if (!r.isSuccess()) {
                return r;
            }

            return emitZeroOrMore(inner, ctx);
        }

        private Result<Unit> emitOptional(Expression inner, EmitContext ctx) {
            // Phase 0.6.0-perf — boolean optional. Failure inside the inner body
            // simply breaks out of the do/while and we restore saved state. Optional
            // always "succeeds" from the caller's perspective.
            var label = "opt_" + ctx.nextLabelId();

            ctx.sb.append(indent(ctx.depth)).append("// optional: ").append(label).append("\n");
            ctx.sb.append(indent(ctx.depth)).append("{\n");
            var body = ctx.indented();

            ctx.sb.append(indent(body.depth)).append("int savedPos_").append(label).append(" = pos;\n");
            ctx.sb.append(indent(body.depth))
                  .append("int savedNodes_")
                  .append(label)
                  .append(" = cst.currentNodeCount();\n");
            ctx.sb.append(indent(body.depth)).append("boolean optOk_").append(label).append(" = false;\n");
            ctx.sb.append(indent(body.depth)).append("do {\n");
            var inner2 = body.indentedWithFailAction(EmitContext.BREAK_FAIL_ACTION);
            var r = emitExpression(inner, inner2);

            if (!r.isSuccess()) {
                return r;
            }

            ctx.sb.append(indent(inner2.depth)).append("optOk_").append(label).append(" = true;\n");
            ctx.sb.append(indent(body.depth)).append("} while (false);\n");
            ctx.sb.append(indent(body.depth)).append("if (!optOk_").append(label).append(") {\n");
            ctx.sb.append(indent(inner2.depth))
                  .append("if (pos >= discardedReach) discardedReach = pos + 1; pos = savedPos_")
                  .append(label)
                  .append(";\n");
            ctx.sb.append(indent(inner2.depth)).append("cst.truncate(savedNodes_").append(label).append(");\n");
            ctx.sb.append(indent(body.depth)).append("}\n");
            ctx.sb.append(indent(ctx.depth)).append("}\n");

            return Result.unitResult();
        }

        private Result<Unit> emitRepetition(Expression.Repetition rep, EmitContext ctx) {
            // min copies, then either ZeroOrMore (max < 0) or (max - min) optionals.
            for (var i = 0; i < rep.min(); i++) {
                var r = emitExpression(rep.expression(), ctx);

                if (!r.isSuccess()) {
                    return r;
                }
            }

            var maxOpt = rep.max();

            if (maxOpt.isEmpty()) {
                return emitZeroOrMore(rep.expression(), ctx);
            }

            var max = maxOpt.unwrap();

            for (var i = rep.min(); i < max; i++) {
                var r = emitOptional(rep.expression(), ctx);

                if (!r.isSuccess()) {
                    return r;
                }
            }

            return Result.unitResult();
        }

        private Result<Unit> emitAnd(Expression inner, EmitContext ctx) {
            // Phase 0.6.0-perf — and-predicate. Inner runs in a do/while; on
            // failure it breaks out and we propagate the parent's failAction
            // (and-predicate fails if its inner fails). On success we restore
            // pos/CST (predicate is non-consuming) and continue.
            var label = "and_" + ctx.nextLabelId();

            ctx.sb.append(indent(ctx.depth)).append("// and-predicate: ").append(label).append("\n");
            ctx.sb.append(indent(ctx.depth)).append("{\n");
            var body = ctx.indented();

            ctx.sb.append(indent(body.depth)).append("int savedPos_").append(label).append(" = pos;\n");
            ctx.sb.append(indent(body.depth))
                  .append("int savedNodes_")
                  .append(label)
                  .append(" = cst.currentNodeCount();\n");
            ctx.sb.append(indent(body.depth)).append("boolean andOk_").append(label).append(" = false;\n");
            ctx.sb.append(indent(body.depth)).append("do {\n");
            var inner2 = body.indentedWithFailAction(EmitContext.BREAK_FAIL_ACTION);
            var r = emitExpression(inner, inner2);

            if (!r.isSuccess()) {
                return r;
            }

            ctx.sb.append(indent(inner2.depth)).append("andOk_").append(label).append(" = true;\n");
            ctx.sb.append(indent(body.depth)).append("} while (false);\n");
            // Always restore saved state: and-predicate is non-consuming.
            ctx.sb.append(indent(body.depth))
                  .append("if (pos >= discardedReach) discardedReach = pos + 1; pos = savedPos_")
                  .append(label)
                  .append(";\n");
            ctx.sb.append(indent(body.depth)).append("cst.truncate(savedNodes_").append(label).append(");\n");
            ctx.sb.append(indent(body.depth))
                  .append("if (!andOk_")
                  .append(label)
                  .append(") { fail(\"&<predicate>\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" }\n");
            ctx.sb.append(indent(ctx.depth)).append("}\n");

            return Result.unitResult();
        }

        private Result<Unit> emitNot(Expression inner, EmitContext ctx) {
            // Phase 0.6.0-perf — not-predicate. Inner runs in a do/while; if it
            // matches we set notMatched=true and bail out via the parent's
            // failAction. If it fails (breaks the do/while) the predicate
            // succeeds. Always restore saved state: not-predicate is
            // non-consuming.
            var label = "not_" + ctx.nextLabelId();

            ctx.sb.append(indent(ctx.depth)).append("// not-predicate: ").append(label).append("\n");
            ctx.sb.append(indent(ctx.depth)).append("{\n");
            var body = ctx.indented();

            ctx.sb.append(indent(body.depth)).append("int savedPos_").append(label).append(" = pos;\n");
            ctx.sb.append(indent(body.depth))
                  .append("int savedNodes_")
                  .append(label)
                  .append(" = cst.currentNodeCount();\n");
            // A failure inside a negative lookahead is the predicate SUCCEEDING, so it must not
            // become the reported furthest failure.
            ctx.sb.append(indent(body.depth)).append("int savedErrorTok_").append(label).append(" = errorTok;\n");
            ctx.sb.append(indent(body.depth)).append("String savedExpected_").append(label).append(" = expected;\n");
            ctx.sb.append(indent(body.depth))
                  .append("int savedFailedKind_")
                  .append(label)
                  .append(" = lastFailedRuleKind;\n");
            ctx.sb.append(indent(body.depth)).append("boolean notMatched_").append(label).append(" = false;\n");
            ctx.sb.append(indent(body.depth)).append("do {\n");
            var inner2 = body.indentedWithFailAction(EmitContext.BREAK_FAIL_ACTION);
            var r = emitExpression(inner, inner2);

            if (!r.isSuccess()) {
                return r;
            }

            ctx.sb.append(indent(inner2.depth)).append("notMatched_").append(label).append(" = true;\n");
            ctx.sb.append(indent(body.depth)).append("} while (false);\n");
            ctx.sb.append(indent(body.depth))
                  .append("if (pos >= discardedReach) discardedReach = pos + 1; pos = savedPos_")
                  .append(label)
                  .append(";\n");
            ctx.sb.append(indent(body.depth)).append("cst.truncate(savedNodes_").append(label).append(");\n");
            ctx.sb.append(indent(body.depth)).append("errorTok = savedErrorTok_").append(label).append(";\n");
            ctx.sb.append(indent(body.depth)).append("expected = savedExpected_").append(label).append(";\n");
            ctx.sb.append(indent(body.depth))
                  .append("lastFailedRuleKind = savedFailedKind_")
                  .append(label)
                  .append(";\n");
            ctx.sb.append(indent(body.depth))
                  .append("if (notMatched_")
                  .append(label)
                  .append(") { fail(\"!<predicate>\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" }\n");
            ctx.sb.append(indent(ctx.depth)).append("}\n");

            return Result.unitResult();
        }

        /**
         * 0.6.1 — Item D — emit a named-capture {@code $name<expr>}. Records the
         * source-byte span of the inner-match into the {@code captures} map on
         * SUCCESS only. On inner failure the parent's failAction fires and
         * captures is left untouched (matches 0.5.x PegEngine.parseCapture).
         * The capture span is taken from the bytes spanned by the consumed
         * tokens, not the tokens themselves — back-references match by raw
         * source-text equality, so trivia between tokens inside the capture is
         * elided naturally (the captured substring is the contiguous source
         * slice from the first token's startAt to the last token's endAt).
         */
        private Result<Unit> emitCapture(Expression.Capture cap, EmitContext ctx) {
            var label = "cap_" + ctx.nextLabelId();
            var indent = indent(ctx.depth);

            ctx.sb.append(indent).append("// capture: $").append(escapeJavaString(cap.name())).append("\n");
            ctx.sb.append(indent).append("int capStartTok_").append(label).append(" = pos;\n");
            ctx.sb.append(indent)
                  .append("int capStartByte_")
                  .append(label)
                  .append(" = pos < tokens.count() ? tokens.startAt(pos) : tokens.input().length();\n");
            // Emit inner; on failure the parent's failAction fires and we never
            // reach the put() below. On success we record the span.
            var innerResult = emitExpression(cap.expression(), ctx);

            if (!innerResult.isSuccess()) {
                return innerResult;
            }

            ctx.sb.append(indent)
                  .append("int capEndByte_")
                  .append(label)
                  .append(" = pos > capStartTok_")
                  .append(label)
                  .append(" ? tokens.endAt(pos - 1) : capStartByte_")
                  .append(label)
                  .append(";\n");
            ctx.sb.append(indent)
                  .append("captures.put(\"")
                  .append(escapeJavaString(cap.name()))
                  .append("\", new long[]{capStartByte_")
                  .append(label)
                  .append(", capEndByte_")
                  .append(label)
                  .append("});\n");

            return Result.unitResult();
        }

        /**
         * 0.6.1 — Item D — emit a capture-scope {@code $(...)}. Snapshots the
         * current captures map on entry; on exit (whether the inner expression
         * succeeded or failed) the map is unconditionally restored. This
         * matches 0.5.x PegEngine.parseCaptureScope which always restores. We
         * wrap the inner emit in a do/while so failure inside breaks out, then
         * we restore captures, then we re-dispatch the parent's failAction if
         * the inner failed — so semantics propagate while ensuring restore.
         */
        private Result<Unit> emitCaptureScope(Expression.CaptureScope cs, EmitContext ctx) {
            var label = "scope_" + ctx.nextLabelId();
            var indent = indent(ctx.depth);

            ctx.sb.append(indent).append("// capture-scope: ").append(label).append("\n");
            ctx.sb.append(indent).append("{\n");
            var body = ctx.indented();

            ctx.sb.append(indent(body.depth))
                  .append("java.util.Map<String, long[]> savedCaptures_")
                  .append(label)
                  .append(" = new java.util.HashMap<>(captures);\n");
            ctx.sb.append(indent(body.depth)).append("boolean scopeOk_").append(label).append(" = false;\n");
            ctx.sb.append(indent(body.depth)).append("do {\n");
            var inner = body.indentedWithFailAction(EmitContext.BREAK_FAIL_ACTION);
            var innerResult = emitExpression(cs.expression(), inner);

            if (!innerResult.isSuccess()) {
                return innerResult;
            }

            ctx.sb.append(indent(inner.depth)).append("scopeOk_").append(label).append(" = true;\n");
            ctx.sb.append(indent(body.depth)).append("} while (false);\n");
            // Unconditional restore — matches 0.5.x.
            ctx.sb.append(indent(body.depth)).append("captures.clear();\n");
            ctx.sb.append(indent(body.depth)).append("captures.putAll(savedCaptures_").append(label).append(");\n");
            // If inner failed inside the do/while, dispatch parent's failAction.
            ctx.sb.append(indent(body.depth))
                  .append("if (!scopeOk_")
                  .append(label)
                  .append(") { ")
                  .append(ctx.failAction)
                  .append(" }\n");
            ctx.sb.append(indent).append("}\n");

            return Result.unitResult();
        }

        /**
         * 0.6.1 — Item D — emit a back-reference {@code $name}. Looks up the
         * captured span; on absent capture, fails. On present capture, compares
         * the captured source substring (bytes [start..end)) against the input
         * bytes starting at the current pos's startAt. On mismatch or
         * insufficient remaining input, fails. On match, advances pos past the
         * matched bytes (to the first token whose startAt >= target byte
         * offset). No CST node emitted — back-references are char-level
         * constructs and were previously parse-time no-ops; preserving the CST
         * shape (no extra nodes) is the simpler choice.
         */
        private Result<Unit> emitBackReference(Expression.BackReference br, EmitContext ctx) {
            var label = "bref_" + ctx.nextLabelId();
            var indent = indent(ctx.depth);
            var name = escapeJavaString(br.name());

            ctx.sb.append(indent).append("// back-reference: $").append(name).append("\n");
            ctx.sb.append(indent).append("{\n");
            var body = indent(ctx.depth + 1);

            ctx.sb.append(body)
                  .append("long[] cap_")
                  .append(label)
                  .append(" = captures.get(\"")
                  .append(name)
                  .append("\");\n");
            ctx.sb.append(body)
                  .append("if (cap_")
                  .append(label)
                  .append(" == null) { fail(\"back-reference $")
                  .append(name)
                  .append(" not captured\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" }\n");
            ctx.sb.append(body)
                  .append("int capLen_")
                  .append(label)
                  .append(" = (int)(cap_")
                  .append(label)
                  .append("[1] - cap_")
                  .append(label)
                  .append("[0]);\n");
            ctx.sb.append(body)
                  .append("int posByte_")
                  .append(label)
                  .append(" = pos < tokens.count() ? tokens.startAt(pos) : tokens.input().length();\n");
            ctx.sb.append(body).append("String inputStr_").append(label).append(" = tokens.input();\n");
            ctx.sb.append(body)
                  .append("if (posByte_")
                  .append(label)
                  .append(" + capLen_")
                  .append(label)
                  .append(" > inputStr_")
                  .append(label)
                  .append(".length()) { fail(\"back-reference $")
                  .append(name)
                  .append("\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" }\n");
            ctx.sb.append(body).append("boolean eq_").append(label).append(" = true;\n");
            ctx.sb.append(body).append("for (int i = 0; i < capLen_").append(label).append("; i++) {\n");
            ctx.sb.append(indent(ctx.depth + 2))
                  .append("if (inputStr_")
                  .append(label)
                  .append(".charAt(posByte_")
                  .append(label)
                  .append(" + i) != inputStr_")
                  .append(label)
                  .append(".charAt((int)cap_")
                  .append(label)
                  .append("[0] + i)) { eq_")
                  .append(label)
                  .append(" = false; break; }\n");
            ctx.sb.append(body).append("}\n");
            ctx.sb.append(body)
                  .append("if (!eq_")
                  .append(label)
                  .append(") { fail(\"back-reference $")
                  .append(name)
                  .append("\", ")
                  .append(ruleKindConst(ctx))
                  .append("); ")
                  .append(ctx.failAction)
                  .append(" }\n");
            // Advance pos past the matched bytes. Empty capture: no advance.
            ctx.sb.append(body).append("if (capLen_").append(label).append(" > 0) {\n");
            ctx.sb.append(indent(ctx.depth + 2))
                  .append("int targetByte_")
                  .append(label)
                  .append(" = posByte_")
                  .append(label)
                  .append(" + capLen_")
                  .append(label)
                  .append(";\n");
            ctx.sb.append(indent(ctx.depth + 2))
                  .append("while (pos < tokens.count() && tokens.startAt(pos) < targetByte_")
                  .append(label)
                  .append(") pos++;\n");
            ctx.sb.append(body).append("}\n");
            ctx.sb.append(indent).append("}\n");

            return Result.unitResult();
        }

        private static <T> Result<T> unsupported(String ruleName, String kind, String detail) {
            return new ParserGenerationError.UnsupportedExpression(ruleName, kind, detail).result();
        }

        /**
         * Return true when {@code expr} contains only char-level constructs
         * (CharClass, Any, possibly wrapped in Group/TokenBoundary/etc., or
         * combined via Sequence/Choice/repetition). Used to decide whether an
         * And/Not predicate is char-level — in which case it's elided since the
         * lexer already disambiguated.
         */
        private static boolean isCharLevelOnly(Expression expr) {
            return switch (expr) {
                case Expression.CharClass __ -> true;
                case Expression.Any __ -> true;
                case Expression.Sequence seq -> seq.elements().stream().allMatch(Renderer::isCharLevelOnly);
                case Expression.Choice ch -> ch.alternatives().stream().allMatch(Renderer::isCharLevelOnly);
                case Expression.ZeroOrMore z -> isCharLevelOnly(z.expression());
                case Expression.OneOrMore o -> isCharLevelOnly(o.expression());
                case Expression.Optional o -> isCharLevelOnly(o.expression());
                case Expression.Repetition r -> isCharLevelOnly(r.expression());
                case Expression.And a -> isCharLevelOnly(a.expression());
                case Expression.Not n -> isCharLevelOnly(n.expression());
                case Expression.TokenBoundary tb -> isCharLevelOnly(tb.expression());
                case Expression.Ignore ig -> isCharLevelOnly(ig.expression());
                case Expression.Capture c -> isCharLevelOnly(c.expression());
                case Expression.CaptureScope cs -> isCharLevelOnly(cs.expression());
                case Expression.Group g -> isCharLevelOnly(g.expression());
                case Expression.Cut __ -> true;
                default -> false;
            };
        }

        /**
         * Phase B.3 no-op: emit a comment explaining the elided behaviour.
         * MIXED-rule char-level constructs (CharClass, BackReference, Dictionary)
         * inside parser rules typically guard tokens that the lexer has already
         * disambiguated; eliding them at parse time matches the token-level
         * semantics. Phase B.4+ may add per-rule char-level fallbacks.
         */
        private static Result<Unit> emitParseTimeNoop(EmitContext ctx, String detail) {
            ctx.sb.append(indent(ctx.depth)).append("// no-op: ").append(detail).append("\n");

            return Result.unitResult();
        }
    }

    /**
     * Mutable per-emit context: depth is fixed per scope; labelCounter is shared
     * across the rule body. The {@code failAction} string is the Java statement
     * that a leaf-level failure should emit to bail out of the enclosing
     * backtrackable scope (rule body, choice alt, ZeroOrMore body, Optional
     * body, And body, Not body). Typically {@code "break;"} when wrapped in a
     * {@code do { ... } while (false);} loop.
     */
    private static final class EmitContext {
        // Top-level fail action used at the rule body root: restore the rule's
        // saved state and return false from parseFoo.
        static final String RULE_BODY_FAIL_ACTION = "if (pos >= discardedReach) discardedReach = pos + 1; pos = savedPos; cst.truncate(savedNodes); return false;";

        // Common fail action: break out of the immediately enclosing
        // do { ... } while (false) loop.
        static final String BREAK_FAIL_ACTION = "break;";

        final String ruleName;
        final int depth;
        final StringBuilder sb;

        final String failAction;

        /**
         * 0.6.1 — Item E. The enclosing rule's classification. Used to gate the
         * MIXED-rule char-level fallback: only MIXED rules emit token-level
         * proxies for {@link Expression.CharClass} and predicates over
         * char-level subtrees. PARSER and LEXER rules retain the previous
         * no-op behavior (PARSER rules shouldn't reach char-level constructs;
         * LEXER rules don't go through this generator).
         */
        final RuleKind ruleKind;

        /**
         * Java identifier of the boolean flag in the enclosing Choice's emitted
         * scope which {@link Renderer#emitCut} sets to {@code true}. {@code null}
         * means no enclosing Choice — Cut becomes a no-op. Inherited across
         * {@code indented()} / {@code indentedWithFailAction()} so Cut nested
         * inside Sequence / Optional / Predicate inside an alternative still
         * targets the alternative's enclosing Choice. Overridden by
         * {@code withCutFlag()} when emitting an inner alternative so a nested
         * Choice's Cut only affects the nested Choice.
         */
        final String cutFlag;
        private final int[] labelCounter;

        EmitContext(String ruleName, int depth, StringBuilder sb, RuleKind ruleKind) {
            this(ruleName, depth, sb, new int[]{0}, RULE_BODY_FAIL_ACTION, null, ruleKind);
        }

        EmitContext(String ruleName,
                    int depth,
                    StringBuilder sb,
                    int[] labelCounter,
                    String failAction,
                    String cutFlag,
                    RuleKind ruleKind) {
            this.ruleName = ruleName;
            this.depth = depth;
            this.sb = sb;
            this.labelCounter = labelCounter;
            this.failAction = failAction;
            this.cutFlag = cutFlag;
            this.ruleKind = ruleKind;
        }

        EmitContext indented() {
            return new EmitContext(ruleName, depth + 1, sb, labelCounter, failAction, cutFlag, ruleKind);
        }

        EmitContext withFailAction(String newFailAction) {
            return new EmitContext(ruleName, depth, sb, labelCounter, newFailAction, cutFlag, ruleKind);
        }

        EmitContext indentedWithFailAction(String newFailAction) {
            return new EmitContext(ruleName, depth + 1, sb, labelCounter, newFailAction, cutFlag, ruleKind);
        }

        EmitContext withCutFlag(String newCutFlag) {
            return new EmitContext(ruleName, depth, sb, labelCounter, failAction, newCutFlag, ruleKind);
        }

        boolean isMixed() {
            return ruleKind == RuleKind.MIXED;
        }

        int nextLabelId() {
            var id = labelCounter[0];

            labelCounter[0] = id + 1;

            return id;
        }
    }

    private static List<Rule> collectParserRules(Grammar grammar, RuleClassifier.Classification classification) {
        var out = new ArrayList<Rule>();

        for (var rule : grammar.rules()) {
            var k = classification.kinds().get(rule.name());

            if (k == RuleKind.PARSER || k == RuleKind.MIXED) {
                out.add(rule);
            }
        }

        return out;
    }

    /**
     * Phase E.1 — public allocation helper. Assigns sequential indices starting
     * at 0 to every PARSER/MIXED rule in source order; the result aligns with
     * the {@code RULE_*_KIND} constants the generator emits and with the rule
     * positions in the parser's emitted {@code RULE_TABLE}. {@link
     * VisitorGenerator} calls this so visitor dispatch shares one source of
     * truth with the parser.
     */
    public static Map<String, Integer> allocateParserRuleKinds(Grammar grammar,
                                                               RuleClassifier.Classification classification) {
        var rules = collectParserRules(grammar, classification);
        var map = new LinkedHashMap<String, Integer>();

        for (var i = 0; i < rules.size(); i++) {
            map.put(rules.get(i).name(),
                    i);
        }

        return map;
    }

    private static String indent(int depth) {
        return "    ".repeat(depth + 1);
    }

    /**
     * Sanitize a kind name into a Java identifier suffix. The DFA builder already
     * generates valid identifiers for inline literals (INLINE_*) and rule names
     * are already valid identifiers; this function therefore just substitutes any
     * stray non-identifier character with underscore as a safety net.
     */
    private static String sanitize(String name) {
        var sb = new StringBuilder(name.length());

        for (var i = 0; i < name.length(); i++) {
            var c = name.charAt(i);

            if (Character.isJavaIdentifierPart(c)) {
                sb.append(c);
            } else {
                sb.append('_');
            }
        }
        // KIND_NAMES may contain entries starting with a digit (none observed but
        // be safe) — prepend underscore.
        if (sb.length() > 0 && !Character.isJavaIdentifierStart(sb.charAt(0))) {
            sb.insert(0, '_');
        }

        return sb.toString()
                 .toUpperCase(Locale.ROOT);
    }

    private static String escapeJavaString(String s) {
        var out = new StringBuilder(s.length() + 4);

        for (var i = 0; i < s.length(); i++) {
            var c = s.charAt(i);

            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20 || c == 0x7f) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }

        return out.toString();
    }

    private static boolean isValidIdentifier(String s) {
        if (s.isEmpty()) {
            return false;
        }

        if (!Character.isJavaIdentifierStart(s.charAt(0))) {
            return false;
        }

        for (var i = 1; i < s.length(); i++) {
            if (!Character.isJavaIdentifierPart(s.charAt(i))) {
                return false;
            }
        }

        return true;
    }

    private static boolean isValidQualifiedPackage(String s) {
        // Required parameter — the package name always comes from generator config.
        if (s.isEmpty()) {
            return true;
        }

        for (var part : s.split("\\.", -1)) {
            if (!isValidIdentifier(part)) {
                return false;
            }
        }

        return true;
    }
}
