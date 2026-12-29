"""
QA Auto-Documentation Router.

Generates QA-oriented documentation for PR changes. The full document is kept
in CodeCrow; task-management comments receive a public test-case preview link.

Supports both single-pass (legacy / small PRs) and multi-stage ULTRATHINKING
pipeline (large PRs with enrichment data).
"""
import logging
from uuid import uuid4
from fastapi import APIRouter, HTTPException, Request
from pydantic import BaseModel, Field, field_validator
from typing import Optional, Dict, Any, List, Literal

from model.enrichment import PrEnrichmentDataDto
from service.qa_documentation.qa_doc_service import QaDocumentationService
from api.event_stream import run_while_connected

logger = logging.getLogger(__name__)

router = APIRouter(tags=["qa-documentation"])


class QaDocumentationRequest(BaseModel):
    """Request payload for QA documentation generation."""
    pr_change_summary: Optional[Dict[str, Any]] = None
    tool_context: Optional[Dict[str, Any]] = None
    source_revision: Optional[str] = None
    project_workspace: Optional[str] = None
    project_namespace: Optional[str] = None
    access_token: Optional[str] = Field(default=None, repr=False)
    oauth_client: Optional[str] = Field(default=None, repr=False)
    oauth_secret: Optional[str] = Field(default=None, repr=False)
    vcs_base_url: Optional[str] = None
    project_id: int
    job_id: Optional[str] = None
    project_name: str
    pr_number: Optional[int] = None
    issues_found: int = 0
    files_analyzed: int = 0
    pr_metadata: Optional[Dict[str, Any]] = None
    template_mode: Literal["RAW", "BASE", "CUSTOM"] = "BASE"
    custom_template: Optional[str] = None
    task_context: Optional[Dict[str, str]] = None

    # Output language for generated documentation (e.g. "English", "Ukrainian", "Spanish")
    output_language: Optional[str] = "English"

    # Per-request AI credentials (from project's AI connection)
    ai_provider: Optional[str] = None
    ai_model: Optional[str] = None
    ai_api_key: Optional[str] = None
    ai_base_url: Optional[str] = None
    ai_custom_parameters: Optional[Dict[str, Any]] = None

    # Raw PR diff from VCS platform — NO truncation, full diff
    diff: Optional[str] = None

    # Delta diff for same-PR re-runs (only new changes since last analysis)
    delta_diff: Optional[str] = None

    # Previous QA documentation from earlier PRs on the same task (for multi-PR accumulation)
    previous_documentation: Optional[str] = None

    # Same-PR re-run flag (from server-side qa_doc_state table)
    is_same_pr_rerun: bool = False

    # Enrichment data (file contents + AST metadata + dependency graph)
    enrichment_data: Optional[PrEnrichmentDataDto] = None

    # Changed file paths extracted from diff
    changed_file_paths: Optional[List[str]] = None

    # Non-secret VCS identifiers used in document context
    vcs_provider: Optional[str] = None
    workspace_slug: Optional[str] = None
    repo_slug: Optional[str] = None
    source_branch: Optional[str] = None
    target_branch: Optional[str] = None

    @field_validator("task_context", mode="before")
    @classmethod
    def normalize_task_context_values(cls, value):
        """Keep nullable provider fields compatible with the string prompt contract."""
        if value is None or not isinstance(value, dict):
            return value
        return {
            key: "" if item is None else str(item)
            for key, item in value.items()
        }


class QaInputCoverage(BaseModel):
    """Coverage of supplied inputs, not a claim of semantic or test completeness."""
    status: Literal["complete", "partial", "unknown"]
    source: Literal["saved_changes", "diff", "analysis_only"]
    provided_file_count: int


class QaDocumentationResponse(BaseModel):
    """Response containing the generated QA documentation."""
    documentation: Optional[str] = None
    documentation_needed: bool = True
    template_mode_used: Optional[Literal["RAW", "BASE", "CUSTOM"]] = None
    input_coverage: Optional[QaInputCoverage] = None


@router.post("/qa-documentation", response_model=QaDocumentationResponse)
async def generate_qa_documentation(
    request: Request,
    payload: QaDocumentationRequest,
):
    """
    Generate QA auto-documentation for a completed PR analysis.

    The endpoint:
    1. Receives analysis summary, task context, diff, enrichment data, and template configuration.
    2. Determines if documentation is needed (LLM decides).
    3. For large PRs: runs 3-stage ULTRATHINKING pipeline (batch → cross-impact → aggregate).
    4. For small PRs: runs single-pass generation.
    5. Returns the document text for CodeCrow storage and test-case extraction.
    """
    logger.info(
        "QA documentation request: project=%s, pr=#%s, mode=%s, diff_size=%d, enrichment=%s, delta=%s",
        payload.project_name, payload.pr_number, payload.template_mode,
        len(payload.diff or ""),
        "yes" if payload.enrichment_data and payload.enrichment_data.has_data() else "no",
        "yes" if payload.delta_diff else "no",
    )

    try:
        qa_service = QaDocumentationService()

        result = await run_while_connected(request, qa_service.generate(
            job_id=payload.job_id,
            pr_change_summary=payload.pr_change_summary,
            repository_context={
                "project_id": payload.project_id, "pr_number": payload.pr_number,
                "source_revision": payload.source_revision, "tool_context": payload.tool_context,
                "project_workspace": payload.project_workspace, "project_namespace": payload.project_namespace,
                "workspace_slug": payload.workspace_slug, "repo_slug": payload.repo_slug,
                "access_token": payload.access_token, "oauth_client": payload.oauth_client,
                "oauth_secret": payload.oauth_secret, "vcs_provider": payload.vcs_provider,
                "vcs_base_url": payload.vcs_base_url,
            },
            project_id=payload.project_id,
            project_name=payload.project_name,
            pr_number=payload.pr_number,
            issues_found=payload.issues_found,
            files_analyzed=payload.files_analyzed,
            pr_metadata=payload.pr_metadata or {},
            template_mode=payload.template_mode,
            custom_template=payload.custom_template,
            task_context=payload.task_context,
            ai_provider=payload.ai_provider,
            ai_model=payload.ai_model,
            ai_api_key=payload.ai_api_key,
            ai_base_url=payload.ai_base_url,
            ai_custom_parameters=payload.ai_custom_parameters,
            diff=payload.diff,
            delta_diff=payload.delta_diff,
            previous_documentation=payload.previous_documentation,
            is_same_pr_rerun=payload.is_same_pr_rerun,
            enrichment_data=payload.enrichment_data,
            changed_file_paths=payload.changed_file_paths,
            workspace_slug=payload.workspace_slug,
            repo_slug=payload.repo_slug,
            source_branch=payload.source_branch,
            target_branch=payload.target_branch,
            vcs_provider=payload.vcs_provider,
            output_language=payload.output_language,
        ))

        return QaDocumentationResponse(
            documentation=result.get("documentation"),
            documentation_needed=result.get("documentation_needed", True),
            template_mode_used=result.get("template_mode_used"),
            input_coverage=result.get("input_coverage"),
        )
    except HTTPException:
        raise
    except Exception as error:
        error_id = str(uuid4())
        failure = error
        seen = set()
        upstream_status = None
        while failure is not None and id(failure) not in seen:
            seen.add(id(failure))
            status = getattr(failure, "status_code", getattr(failure, "code", None))
            if isinstance(status, int) and 400 <= status <= 599:
                upstream_status = status
                break
            cause = failure.__cause__ or failure.__context__
            if cause is None:
                break
            failure = cause
        detail = {
            "error": "qa_generation_failed",
            "error_id": error_id,
            "error_type": type(failure).__name__,
            "upstream_status": upstream_status,
        }
        logger.exception(
            "QA documentation failed: error_id=%s project_id=%s pr=%s provider=%s model=%s "
            "error_type=%s upstream_status=%s; not automatically retried",
            error_id, payload.project_id, payload.pr_number, payload.ai_provider, payload.ai_model,
            detail["error_type"], upstream_status,
        )
        # Provider messages may contain private request data; return only diagnostic metadata.
        raise HTTPException(status_code=500, detail=detail) from error
