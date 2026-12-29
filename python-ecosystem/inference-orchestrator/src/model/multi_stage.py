"""
Multi-Stage Review Models.

These models are used for the multi-stage PR review process:
- Stage 0: Planning (ReviewPlan)
- Stage 1: File-by-file review (FileReviewOutput, FileReviewBatchOutput)
- Stage 2: Cross-file analysis (CrossFileAnalysisResult)
"""

import json
import logging
from typing import ClassVar, Optional, List, Literal
from pydantic import BaseModel, ConfigDict, Field, create_model, field_validator

from model.output_schemas import CausalLine, CodeReviewIssue


class SpecialistQuestion(BaseModel):
    category: Literal["security", "state_integrity", "concurrency"]
    question: str = Field(description="A remaining failure hypothesis, including its source or build evidence and the check that would resolve it.")


class FileReviewOutput(BaseModel):
    """Stage 1 Output: Single file review result."""
    file: str
    analysis_summary: str
    issues: List[CodeReviewIssue] = Field(
        default_factory=list,
        description="Current actionable defects plus matched previous-issue resolutions; omit successful fixes, praise, INFO notes, and speculative advice",
    )
    confidence: str = Field(
        default="MEDIUM",
        description="Confidence level (HIGH/MEDIUM/LOW)",
    )
    note: str = Field(default="", description="Optional analysis note")
    specialistQuestions: Optional[List[SpecialistQuestion]] = Field(default=None, description="Outstanding specialist questions after source review. An empty list means no supplemental pass is needed.")

    @field_validator("specialistQuestions", mode="before")
    @classmethod
    def usable_specialist_questions(cls, value):
        if value is None:
            return None
        if isinstance(value, list) and all(isinstance(q, SpecialistQuestion) or
                isinstance(q, dict) and q.get("category") in ("security", "state_integrity", "concurrency")
                and isinstance(q.get("question"), str) and q["question"].strip() for q in value):
            return value
        logging.getLogger(__name__).info("Ignoring malformed optional specialist routing; using batch cues")
        return None

    @field_validator("issues", mode="before")
    @classmethod
    def normalize_null_issues(cls, value):
        """Treat an explicit JSON null like the field's existing empty default."""
        return [] if value is None else value

    @field_validator("note", mode="before")
    @classmethod
    def normalize_null_note(cls, value):
        """Keep the internal note contract string-only for tolerant LLM input."""
        return "" if value is None else value

    @field_validator("confidence", mode="before")
    @classmethod
    def normalize_null_confidence(cls, value):
        """Use the neutral confidence when an LLM emits an explicit null."""
        return "MEDIUM" if value is None else value


class FileReviewBatchOutput(BaseModel):
    """Stage 1 Output: Batch of file reviews."""
    reviews: List[FileReviewOutput] = Field(description="List of review results for the files in the batch")
    _requested_paths: ClassVar[frozenset[str]] = frozenset()

    @classmethod
    def for_paths(cls, paths):
        paths = list(dict.fromkeys(paths))

        def require_file_slots(schema):
            review = schema['properties']['reviews']['items']
            schema['properties']['reviews'] = dict(
                type='object', additionalProperties=False,
                properties={path: review for path in paths},
                required=paths,
            )

        # Declare coverage during generation; existing validation still owns partial output.
        model = create_model(cls.__name__, __base__=cls,
                             __config__=ConfigDict(json_schema_extra=require_file_slots))
        model._requested_paths = frozenset(paths)
        return model

    @classmethod
    def _requested_path(cls, path):
        if isinstance(path, str) and path not in cls._requested_paths:
            stripped = path.strip()
            if stripped in cls._requested_paths:
                return stripped
        return path

    @field_validator("reviews", mode="before")
    @classmethod
    def normalize_path_reviews(cls, value):
        value = cls.decode_json_reviews(value)
        if isinstance(value, dict):
            reviews = {}
            normalized = 0
            for key, review in value.items():
                path = cls._requested_path(key)
                if path in reviews:
                    raise ValueError('Duplicate review file after path normalization')
                if isinstance(review, dict):
                    file = review.get('file', key)
                    if cls._requested_path(file) != path:
                        raise ValueError('Review file must match its path key')
                    normalized += key != path or file != path
                    review = dict(review, file=path)
                reviews[path] = review
            if normalized:
                logging.getLogger(__name__).info(
                    "Normalized whitespace on %d requested Stage 1 review paths", normalized)
            return list(reviews.values())
        return value

    @classmethod
    def decode_json_reviews(cls, value):
        """Normalize an encoded array without changing any review or finding."""
        if not isinstance(value, str):
            return value
        try:
            return json.loads(value)
        except json.JSONDecodeError:
            # Some providers include the enclosing object's final brace inside
            # this string. Only that redundant delimiter is unambiguous.
            decoded, end = json.JSONDecoder().raw_decode(value.lstrip())
            if isinstance(decoded, list) and value.lstrip()[end:].strip() == "}":
                return decoded
            raise


class ReviewFile(BaseModel):
    """File details for review planning."""
    path: str
    focus_areas: List[str] = Field(default_factory=list, description="Specific areas to focus on (SECURITY, ARCHITECTURE, etc.)")
    risk_level: str = Field(default="MEDIUM", description="CRITICAL, HIGH, MEDIUM, or LOW")


class FileGroup(BaseModel):
    """Group of files to be reviewed together."""
    group_id: str
    priority: str = Field(description="CRITICAL, HIGH, MEDIUM, LOW")
    rationale: str
    files: List[ReviewFile]


class FileToSkip(BaseModel):
    """File skipped from deep review."""
    path: str
    reason: str


class ReviewPlan(BaseModel):
    """Stage 0 Output: Plan for the review scanning."""
    analysis_summary: str
    file_groups: List[FileGroup]
    files_to_skip: List[FileToSkip] = Field(default_factory=list)
    cross_file_concerns: List[str] = Field(default_factory=list, description="Hypotheses to verify in Stage 2")


class CrossFileIssue(BaseModel):
    """Concrete actionable defect that remains across changed files (Stage 2)."""
    id: str
    severity: str
    category: str
    title: str
    primary_file: str = Field(default="", description="The single most relevant file where this issue should be annotated")
    line: Optional[int] = Field(default=None, description="Line number in primary_file where the issue is most evident")
    causalChangedLine: CausalLine = Field(default=None, description="HEAD line of the change causing an unchanged consequence in primary_file")
    codeSnippet: Optional[str] = Field(default=None, description="Verbatim code line from primary_file that anchors this issue")
    affected_files: List[str]
    description: str = Field(description="Concrete defect that remains in the post-change code; never a successful fix, praise, or optional standardization")
    hypothesis: str = Field(default="", description="Concrete trigger, violated behavior and impact that exact source or relationships could disprove")
    evidenceGaps: List[str] = Field(default_factory=list, description="Focused unresolved facts; missing optional evidence is unknown")
    evidence: str = Field(description="Visible post-change evidence proving the current harmful interaction")
    evidenceRefs: List[str] = Field(
        default_factory=list,
        description="Stable structural Evidence IDs visible to the invocation and used by this issue",
    )
    claimKind: str = Field(
        default="",
        description=(
            "Exact analysis-plugin evidence class named in the prompt; "
            "requires matching evidenceRefs and plugin approval when non-empty. "
            "Structural relationship presence alone is not defect proof."
        ),
    )
    findingScope: str = Field(
        default="CONCRETE_DEFECT",
        description=(
            "CONCRETE_DEFECT, DUPLICATION, or TASK_COVERAGE_GAP. "
            "TASK_COVERAGE_GAP is publication-gated against the complete PR "
            "state and cannot be inferred from an incremental delta or a RAG miss."
        ),
    )
    coverageEvidenceRefs: List[str] = Field(
        default_factory=list,
        description=(
            "PRF### or DELTA### references copied from the bounded PR evidence "
            "ledger when findingScope is TASK_COVERAGE_GAP."
        ),
    )
    coverageRegression: bool = Field(
        default=False,
        description=(
            "True only when the current incremental delta visibly removes task "
            "behavior; it requires a cited DELTA### excerpt containing removal evidence."
        ),
    )
    business_impact: str = Field(description="Concrete behavior or operation that is currently broken")
    suggestion: str = Field(description="Code change still required; never work already present in the diff")

    @field_validator("primary_file", "claimKind", "hypothesis", mode="before")
    @classmethod
    def normalize_null_empty_strings(cls, value):
        """Apply the existing empty-string defaults to explicit JSON nulls."""
        return "" if value is None else value

    @field_validator("evidenceRefs", "coverageEvidenceRefs", "evidenceGaps", mode="before")
    @classmethod
    def normalize_null_empty_lists(cls, value):
        """Apply the existing empty-list defaults to explicit JSON nulls."""
        return [] if value is None else value

    @field_validator("findingScope", mode="before")
    @classmethod
    def normalize_null_finding_scope(cls, value):
        """Apply the existing concrete-defect default to explicit JSON null."""
        return "CONCRETE_DEFECT" if value is None else value

    @field_validator("coverageRegression", mode="before")
    @classmethod
    def normalize_null_coverage_regression(cls, value):
        """Apply the existing non-regression default to explicit JSON null."""
        return False if value is None else value


class CrossFileAnalysisResult(BaseModel):
    """Stage 2 Output: Cross-file architectural analysis."""
    pr_risk_level: str
    cross_file_issues: List[CrossFileIssue]
    pr_recommendation: str
    confidence: str
