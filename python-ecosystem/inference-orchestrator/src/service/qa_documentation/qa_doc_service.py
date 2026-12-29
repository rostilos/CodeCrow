"""
QA Documentation Generation Service.

Thin coordinator that creates the LLM instance and delegates to
the multi-stage QaDocOrchestrator for actual generation.

The orchestrator handles:
- Relevance checking (should docs be generated?)
- Multi-stage ULTRATHINKING pipeline (for large PRs with enrichment)
- Single-pass fallback (for small PRs or missing enrichment)
- Footer/marker management
"""

import os
import logging
from typing import Dict, Any, Optional, List
from dotenv import load_dotenv

from llm.llm_factory import LLMFactory
from llm.reasoning_policy import bounded_output_token_limit, output_token_request_kwargs
from model.enrichment import PrEnrichmentDataDto
from service.qa_documentation.base_orchestrator import BaseOrchestrator
from service.qa_documentation.qa_doc_orchestrator import QaDocOrchestrator

logger = logging.getLogger(__name__)


class QaDocumentationService:
    """
    Generates QA-oriented documentation for completed PR analyses.

    Creates the LLM, then delegates to QaDocOrchestrator which runs the
    3-stage pipeline or single-pass depending on PR size.
    """

    def __init__(self):
        load_dotenv(interpolate=False)
        self._ai_provider = os.environ.get("QA_DOC_AI_PROVIDER", os.environ.get("AI_PROVIDER", "openrouter"))
        self._ai_model = os.environ.get("QA_DOC_AI_MODEL", os.environ.get("AI_MODEL", "google/gemini-2.0-flash"))
        self._ai_api_key = os.environ.get("QA_DOC_AI_API_KEY", os.environ.get("AI_API_KEY", ""))

    # ------------------------------------------------------------------
    # Public API
    # ------------------------------------------------------------------

    async def generate(
        self,
        project_id: int,
        project_name: str,
        pr_number: Optional[int],
        issues_found: int,
        files_analyzed: int,
        pr_metadata: Dict[str, Any],
        template_mode: str,
        custom_template: Optional[str],
        task_context: Optional[Dict[str, str]],
        ai_provider: Optional[str] = None,
        ai_model: Optional[str] = None,
        ai_api_key: Optional[str] = None,
        ai_base_url: Optional[str] = None,
        ai_custom_parameters: Optional[Dict[str, Any]] = None,
        diff: Optional[str] = None,
        delta_diff: Optional[str] = None,
        previous_documentation: Optional[str] = None,
        is_same_pr_rerun: bool = False,
        enrichment_data: Optional[PrEnrichmentDataDto] = None,
        changed_file_paths: Optional[List[str]] = None,
        workspace_slug: Optional[str] = None,
        repo_slug: Optional[str] = None,
        source_branch: Optional[str] = None,
        target_branch: Optional[str] = None,
        vcs_provider: Optional[str] = None,
        output_language: Optional[str] = "English",
        pr_change_summary: Optional[Dict[str, Any]] = None,
        repository_context: Optional[Dict[str, Any]] = None,
        job_id: Optional[str] = None,
    ) -> Dict[str, Any]:
        """
        Generate QA documentation for a completed analysis.

        Delegates to QaDocOrchestrator which decides between multi-stage
        and single-pass based on PR size and available data.

        Returns:
            {"documentation_needed": bool, "documentation": str | None}
        """
        from service.review.change_summary import compatible_change_summary
        pr_change_summary = compatible_change_summary(
            pr_change_summary, project_id, pr_number, (repository_context or {}).get("source_revision"),
        )
        context_tokens = pr_metadata.get("maxAllowedTokens", pr_metadata.get("max_allowed_tokens"))
        llm = self._create_llm(
            ai_provider=ai_provider,
            ai_model=ai_model,
            ai_api_key=ai_api_key,
            ai_base_url=ai_base_url,
            ai_custom_parameters=ai_custom_parameters,
            max_tokens=BaseOrchestrator.request_output_token_limit(context_tokens),
        )

        from llm.execution_authorization import authorize_model
        from llm.inference_observer import observe_model
        llm = authorize_model(llm, project_id=project_id, operation="qa_documentation",
                            model=ai_model or self._ai_model, provider=ai_provider or self._ai_provider,
                            api_key=ai_api_key or self._ai_api_key)
        llm = observe_model(llm, project_id=project_id, operation="qa_documentation", job_id=job_id,
                            model=ai_model or self._ai_model, provider=ai_provider or self._ai_provider,
                            api_key=ai_api_key or self._ai_api_key)

        from service.qa_documentation.repository_tools import qa_repository_tools
        async with qa_repository_tools(llm, pr_change_summary, repository_context) as agent:
            orchestrator = QaDocOrchestrator(llm=llm, agent_service=agent)
            result = await orchestrator.run(
                pr_change_summary=pr_change_summary,
                project_name=project_name,
                pr_number=pr_number,
                issues_found=issues_found,
                files_analyzed=files_analyzed,
                pr_metadata=pr_metadata,
                template_mode=template_mode,
                custom_template=custom_template,
                task_context=task_context,
                diff=diff,
                delta_diff=delta_diff,
                enrichment_data=enrichment_data,
                changed_file_paths=changed_file_paths,
                previous_documentation=previous_documentation,
                is_same_pr_rerun=is_same_pr_rerun,
                workspace_slug=workspace_slug,
                repo_slug=repo_slug,
                source_branch=source_branch,
                target_branch=target_branch,
                vcs_provider=vcs_provider,
                output_language=output_language,
            )

        logger.info(
            "QA documentation %s for PR #%s (project %s), length=%d",
            "generated" if result.get("documentation_needed") else "skipped",
            pr_number, project_name,
            len(result.get("documentation") or ""),
        )
        return result

    # ------------------------------------------------------------------
    # Private helpers
    # ------------------------------------------------------------------

    def _create_llm(
        self,
        ai_provider=None,
        ai_model=None,
        ai_api_key=None,
        ai_base_url=None,
        ai_custom_parameters=None,
        max_tokens=None,
    ):
        """Create LLM instance. Prefers per-request credentials over server-level env vars."""
        provider = ai_provider or self._ai_provider
        model = ai_model or self._ai_model
        api_key = ai_api_key or self._ai_api_key
        llm = LLMFactory.create_llm(
            ai_model=model,
            ai_provider=provider,
            ai_api_key=api_key,
            temperature=0.3,  # Slightly creative for documentation
            ai_base_url=ai_base_url,
            ai_custom_parameters=ai_custom_parameters,
            max_tokens=max_tokens,
        )
        profile = getattr(llm, "profile", None)
        model_limit = profile.get("max_output_tokens") if isinstance(profile, dict) else None
        if max_tokens and type(model_limit) is int and 0 < model_limit < max_tokens:
            output_limit = bounded_output_token_limit(llm, model_limit)
            for field, value in output_token_request_kwargs(llm, output_limit).items():
                setattr(llm, field, value)
        return llm
