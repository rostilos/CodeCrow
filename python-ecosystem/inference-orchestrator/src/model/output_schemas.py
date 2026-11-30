"""
Output Schemas for MCP Agent.

These Pydantic models are used with MCPAgent's output_schema parameter
to ensure structured JSON output from the LLM.
"""

from typing import Annotated, Literal, Optional, List, Union
from pydantic import BaseModel, BeforeValidator, Field, field_validator


def _causal_line(value):
    try:
        return int(value) if not isinstance(value, bool) and int(value) > 0 else None
    except (ValueError, TypeError, OverflowError):
        return None


CausalLine = Annotated[Optional[int], BeforeValidator(_causal_line)]


class CodeReviewIssue(BaseModel):
    """A current actionable defect, or a matched historical issue resolution."""
    # Optional issue identifier (preserve DB/client-side ids for reconciliation)
    id: Optional[str] = Field(default=None, description="Optional issue id to link to existing issues")
    severity: str = Field(description="Defect severity: HIGH, MEDIUM, or LOW. INFO is historical compatibility only and must not be used for a new finding.")
    category: str = Field(description="Issue category: SECURITY, PERFORMANCE, CODE_QUALITY, BUG_RISK, STYLE, DOCUMENTATION, BEST_PRACTICES, ERROR_HANDLING, TESTING, or ARCHITECTURE")
    file: str = Field(description="File path where the issue is located")
    anchorSide: Literal["HEAD", "BASE"] = Field(
        default="HEAD",
        description="Source side for annotation. HEAD normally; BASE only for a whole-file deletion. The host derives this from the diff.",
    )
    line: Union[int, str] = Field(description="Best-effort line number hint (the system verifies the exact position using codeSnippet)")

    @field_validator('anchorSide', mode='before')
    @classmethod
    def normalize_anchor_side(cls, value):
        return "BASE" if str(value or "").upper() == "BASE" else "HEAD"

    @field_validator('line', mode='before')
    @classmethod
    def parse_line_to_int(cls, v) -> int:
        """Normalize line to an integer. Handles range strings like '42-45' by taking the start."""
        if v is None:
            return 0
        if isinstance(v, int):
            return v
        if isinstance(v, float):
            return int(v)
        if isinstance(v, str):
            s = v.strip()
            # Handle range "42-45" → 42
            dash_idx = s.find('-')
            if dash_idx > 0:
                s = s[:dash_idx].strip()
            try:
                return int(s)
            except ValueError:
                return 0
        return 0

    scope: str = Field(default="LINE", description="Issue scope: LINE (single line), BLOCK (contiguous block), FUNCTION (entire function/method), or FILE (whole file / architectural)")

    @field_validator('scope', mode='before')
    @classmethod
    def normalize_scope(cls, v) -> str:
        """Normalize scope to one of LINE, BLOCK, FUNCTION, FILE."""
        if v is None:
            return "LINE"
        s = str(v).strip().upper()
        valid = {"LINE", "BLOCK", "FUNCTION", "FILE"}
        # Handle aliases
        aliases = {"METHOD": "FUNCTION", "RANGE": "BLOCK", "CLASS": "FILE", "MODULE": "FILE", "GLOBAL": "FILE"}
        if s in valid:
            return s
        if s in aliases:
            return aliases[s]
        return "LINE"

    title: Optional[str] = Field(default=None, description="Short issue title, max 10 words (e.g., 'Missing null check in user lookup')")
    reason: str = Field(description="For a new/active finding: detailed evidence and impact for a defect that remains in post-change code. A matched historical isResolved record preserves the original defect narrative. Never create a new record for a successful fix, praise, or optional verification. Use Markdown formatting for readability.")
    suggestedFixDescription: str = Field(description="For a new/active finding: a code change that is still required. A matched historical isResolved record may preserve its original fix text. Never suggest work the current diff already implements for a new finding. Use Markdown formatting for readability.")
    suggestedFixDiff: Optional[str] = Field(default=None, description="Optional unified diff format patch for the fix")
    isResolved: bool = Field(default=False, description="True only when this id exactly matches a supplied previous issue that the current change resolves; never use for a newly observed correct fix")
    # Resolution tracking fields
    resolutionReason: Optional[str] = Field(default=None, description="Compatibility field for the client-facing explanation of how a matched historical issue was resolved")
    resolutionExplanation: Optional[str] = Field(default=None, description="Explanation of how the issue was resolved (separate from original reason)")
    resolvedInCommit: Optional[str] = Field(default=None, description="Commit hash where the issue was resolved")
    # Additional fields preserved from previous issues during reconciliation
    visibility: Optional[str] = Field(default=None, description="Issue visibility status")
    codeSnippet: str = Field(default="", description="Verbatim annotation source for NEW FINDINGS. For an unchanged consequence in the same changed file, supply causalChangedLine and explain the connection. Whole-file deletions use BASE source. A matched historical issue with isResolved=true may retain its original snippet.")
    causalChangedLine: CausalLine = Field(default=None, description="HEAD line of the added or modified line causing a defect at an unchanged annotation in this file.")
    hypothesis: str = Field(
        default="",
        description="Concrete failure hypothesis: the trigger, violated behavior and observable impact. Do not claim certainty from another model's agreement.",
    )
    evidenceGaps: List[str] = Field(
        default_factory=list,
        description="Focused unresolved facts that could support or disprove the hypothesis; missing optional context is not proof of a defect.",
    )
    evidenceRefs: List[str] = Field(
        default_factory=list,
        description=(
            "Stable structural Evidence IDs visible to the invocation that the "
            "finding relies on. Leave empty when the finding relies only on "
            "the current file/diff."
        ),
    )
    claimKind: str = Field(
        default="",
        description=(
            "Exact analysis-plugin evidence class named in the prompt for "
            "this relationship claim. A non-empty value requires matching "
            "evidenceRefs and plugin validation. Structural relationship "
            "presence is context, not proof that the relationship is defective. "
            "Leave empty for a generic defect proved directly by changed source."
        ),
    )
    relatedLocations: List[str] = Field(
        default_factory=list,
        description=(
            "Additional repository-relative file:line locations consolidated "
            "under the same root-cause finding. The primary file and line remain "
            "in file/line; this list prevents semantic deduplication from losing "
            "other affected locations."
        ),
    )

    @field_validator('codeSnippet', mode='before')
    @classmethod
    def coerce_code_snippet(cls, v) -> str:
        """Coerce None to empty string so reconciliation code can pass None safely."""
        if v is None:
            return ""
        return str(v).strip()

    @field_validator('isResolved', mode='before')
    @classmethod
    def normalize_null_resolution_state(cls, v):
        """Treat an explicit JSON null like the field's existing false default."""
        return False if v is None else v

    @field_validator('evidenceRefs', 'relatedLocations', 'evidenceGaps', mode='before')
    @classmethod
    def normalize_null_empty_lists(cls, v):
        """Treat an explicit JSON null like the fields' existing empty defaults."""
        return [] if v is None else v

    @field_validator('claimKind', 'hypothesis', mode='before')
    @classmethod
    def normalize_null_claim_kind(cls, v):
        """Keep the internal claim-kind contract string-only for tolerant input."""
        return "" if v is None else v


class CodeReviewOutput(BaseModel):
    """Schema for the complete code review output."""
    comment: str = Field(description="High-level summary of the PR analysis with key findings and recommendations")
    issues: List[CodeReviewIssue] = Field(default_factory=list, description="List of identified issues in the code")


class SummarizeOutput(BaseModel):
    """Schema for PR summarization output."""
    summary: str = Field(description="Comprehensive summary of the PR changes, purpose, and impact")
    diagram: str = Field(default="", description="Visual diagram of the changes (Mermaid or ASCII format)")
    diagramType: str = Field(default="MERMAID", description="Type of diagram: MERMAID or ASCII")


class DeduplicatedIssueList(BaseModel):
    """Schema for LLM-driven deduplication result.

    The LLM returns the *indices* (0-based) of issues that should be **kept**.
    Any index NOT present in ``kept_indices`` is considered a duplicate and will
    be dropped.
    """
    kept_indices: List[int] = Field(
        description=(
            "0-based indices of issues to KEEP from the provided list.  "
            "Omit any index whose issue is a semantic duplicate of another "
            "kept issue."
        )
    )


class SemanticDuplicateGroup(BaseModel):
    """One explicit, high-confidence semantic duplicate decision."""

    keeper_index: int = Field(
        description="Batch-local index of the best representative to keep."
    )
    duplicate_indices: List[int] = Field(
        default_factory=list,
        description=(
            "Batch-local indices sharing the keeper's root cause or fully contained "
            "in it; never distinct atomic findings whose existing reports already "
            "fully cover the keeper. Use covered_summaries for that case."
        ),
    )
    confidence: str = Field(
        description=(
            "HIGH, MEDIUM, or LOW confidence. Only HIGH decisions are eligible "
            "for host-side merging."
        ),
    )
    rationale: str = Field(
        default="",
        description=(
            "Explain shared cause or complete containment, and why separate retained "
            "findings for distinct root causes do not already fully cover the keeper."
        ),
    )
    merged_reason: str = Field(
        default="",
        description=(
            "Combined evidence and impact preserving every assertion of the existing "
            "keeper and useful evidence from every removed member; do not invent a "
            "broader union."
        ),
    )


class SemanticCoveredSummary(BaseModel):
    """A redundant summary of multiple independently retained defects."""

    summary_index: int
    covered_by_indices: List[int] = Field(default_factory=list)
    confidence: str
    rationale: str = Field(default="", description="Why the retained findings cover every defect in this summary.")


class SemanticDeduplicationDecision(BaseModel):
    """Recall-safe semantic dedup output.

    Findings omitted from duplicate_groups are retained. This is intentionally
    safer than a kept-index allowlist, where a malformed or incomplete response
    can accidentally delete unrelated findings.
    """

    duplicate_groups: List[SemanticDuplicateGroup] = Field(default_factory=list)
    covered_summaries: List[SemanticCoveredSummary] = Field(default_factory=list)


class AskOutput(BaseModel):
    """Schema for ask command output."""
    answer: str = Field(description="Well-formatted markdown answer to the user's question")


# ── Reconciliation-specific schemas ──────────────────────────────────────

class ReconciliationIssueDecision(BaseModel):
    """A decision about an existing issue, with current evidence if it persists."""
    issueId: str = Field(description="The original issue ID (copied from the 'id' field of the previous issue)")
    isResolved: Optional[bool] = Field(default=None, description="true: original defect fixed; false: original defect still present; null: cannot determine")
    resolutionReason: str = Field(description="Current evidence explaining the decision, or why verification is incomplete")
    filePath: Optional[str] = Field(default=None, description="Exact current repository path for a still-present HEAD issue")
    lineNumber: Optional[int] = Field(default=None, description="1-based first line of codeSnippet in the current file")
    endLineNumber: Optional[int] = Field(default=None, description="1-based last line of codeSnippet in the current file")
    codeSnippet: Optional[str] = Field(default=None, description="Complete verbatim contiguous current-source excerpt proving the original defect still exists; no diff markers or ellipses")


class ReconciliationOutput(BaseModel):
    """One explicit decision per submitted issue; omissions remain unverified."""
    comment: str = Field(description="Summary of fixed, still-present and unverified issues")
    issues: List[ReconciliationIssueDecision] = Field(
        default_factory=list,
        description="A decision for every submitted issue, including still-present and uncertain issues"
    )
