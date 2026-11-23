"""
Shared prompt fragments reused across multiple stages.
"""

ISSUE_CATEGORIES = """
Available issue categories (use EXACTLY one of these values):
- SECURITY: vulnerabilities, injection, broken auth/authorization, unsafe data handling
- PERFORMANCE: measurable waste — redundant I/O, N+1 queries, unbounded work, resource leaks
- CODE_QUALITY: code smells, complexity, dead code, confusing structure with real cost
- BUG_RISK: logic errors, edge cases, null/unsafe dereferences, broken invariants
- STYLE: naming and readability defects that measurably impair comprehension
- DOCUMENTATION: comments/docs the code contradicts, or missing docs for changed public contracts
- BEST_PRACTICES: framework/language misuse demonstrated by the changed code
- ERROR_HANDLING: swallowed failures, wrong recovery, missing error paths on fallible operations
- TESTING: broken tests, missing coverage of changed behavior, untestable designs
- ARCHITECTURE: cross-file design defects, coupling violations, SOLID breaches, DRY violations, layering violations
"""

CAUSAL_ANCHOR_INSTRUCTIONS = """
CAUSAL ANCHORING:
- Anchor file/primary_file, line and codeSnippet to the changed cause in a visible reviewable PR diff hunk when the cause is a changed line. Cite unchanged downstream consequences in reason/evidence and relatedLocations.
- Incompleteness-of-change findings are in scope: when a change in one hunk requires a matching update elsewhere in the same changed file (a caller the diff did not update, a validation the new path bypasses, a sibling function that now uses a stale constant or contract, a test that no longer exercises the new behavior), anchor to the exact current-source line of the un-updated code in that changed file and name the hunk that required the update in reason. The codeSnippet must still be an exact verbatim line from that file's visible current source.
- For partial deletions, copy an exact surviving current-source line at the removal boundary inside that hunk and explain the removed behavior's causal link. Never substitute an unrelated nearby line.
"""

CODE_SNIPPET_AND_SCOPE_INSTRUCTIONS = """
LINE, CODE SNIPPET, AND SCOPE CONTRACT:
- "line" is a best-effort line number in the new version; the system re-anchors using codeSnippet.
- For every NEW finding, "codeSnippet" is mandatory. Copy one exact, verbatim source line from the visible current/new-side diff or file context, preserving whitespace and quotes. Never fabricate, annotate, shorten, or paraphrase it.
- Prefer a source line in a visible reviewable diff hunk; for incompleteness-of-change findings, use the exact current-source line of the un-updated code in the same changed file. In every case codeSnippet must be one verbatim line from the file's visible current/new-side source.
- Empty or non-matching codeSnippet values cause a NEW finding to be discarded.
- Sole exception: an exact previous issue returned with isResolved=true is a historical lifecycle update, not a new finding. It may reuse the supplied previous codeSnippet even when that fixed line is absent from current source, and it may omit codeSnippet when no historical snippet was supplied.
- "scope" is required and must be one of LINE, BLOCK, FUNCTION, FILE. Use LINE only when one line fully captures the problem; use BLOCK/FUNCTION/FILE for wider issues.
- Do not compute endLine or line ranges.
""" + CAUSAL_ANCHOR_INSTRUCTIONS

ISSUE_DEDUPLICATION_INSTRUCTIONS = (
    "ATOMIC: 1 root/issue. Repeats: relatedLocations."
)

SUGGESTED_FIX_DIFF_FORMAT = """
📝 SUGGESTED FIX DIFF FORMAT:
When providing suggestedFixDiff, use standard unified diff format:

```
--- a/path/to/file.ext
+++ b/path/to/file.ext
@@ -START_LINE,COUNT +START_LINE,COUNT @@
  context line (unchanged)
-removed line (starts with minus)
+added line (starts with plus)
  context line (unchanged)
```

RULES:
1. Include file path headers: `--- a/file` and `+++ b/file`
2. Include hunk header: `@@ -old_start,old_count +new_start,new_count @@`
3. Prefix removed lines with `-` (minus)
4. Prefix added lines with `+` (plus)
5. Prefix context lines with ` ` (single space)
6. Include 1-3 context lines before/after changes
7. Use actual file path from the issue
8. The line numbers in @@ must match the ACTUAL lines in the file

EXAMPLE:
"suggestedFixDiff": "--- a/src/service/user_service.ext\n+++ b/src/service/user_service.ext\n@@ -45,3 +45,4 @@\n findById(id) {\n-    return repo.findById(id);\n+    return repo.findById(id)\n+        .orElseThrow(NotFoundException());\n }"

DO NOT use markdown code blocks inside the JSON value.
"""

ADDITIONAL_INSTRUCTIONS = (
    "CRITICAL INSTRUCTIONS:\n"
    "1. You have a LIMITED number of steps (max 120). Plan efficiently - do NOT make unnecessary tool calls.\n"
    "2. After retrieving the diff, analyze it and produce your final JSON response IMMEDIATELY.\n"
    "3. Do NOT retrieve every file individually - use the diff output to identify issues.\n"
    "4. Your FINAL response must be ONLY a valid JSON object with 'comment' and 'issues' fields.\n"
    "5. The 'issues' field MUST be a JSON array [], NOT an object with numeric string keys.\n"
    "6. If you cannot complete the review within your step limit, output your partial findings in JSON format.\n"
    "7. Do NOT include any markdown formatting, explanations, or other text - only the JSON structure.\n"
    "8. STOP making tool calls and produce output once you have enough information to analyze.\n"
    "9. If you encounter errors with MCP tools, proceed with available information and note limitations in the comment field.\n"
    "10. Do not infer risk solely from filename, extension, or directory labels; use the diff, metadata, task context, and retrieved code evidence."
)
