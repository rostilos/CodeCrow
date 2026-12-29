from typing import Any, Dict, List, Optional
import json
from model.dtos import IssueDTO
from utils.prompts.prompt_constants import (
    ADDITIONAL_INSTRUCTIONS,
    CODE_SNIPPET_AND_SCOPE_INSTRUCTIONS,
    ISSUE_DEDUPLICATION_INSTRUCTIONS,
    BRANCH_REVIEW_PROMPT_TEMPLATE,
    BRANCH_RECONCILIATION_DIRECT_PROMPT_TEMPLATE,
    STAGE_0_PLANNING_PROMPT_TEMPLATE,
    STAGE_1_BATCH_PROMPT_TEMPLATE,
    STAGE_2_CROSS_FILE_PROMPT_TEMPLATE,
    STAGE_3_AGGREGATION_PROMPT_TEMPLATE,
    STAGE_1_MCP_TOOL_SECTION,
    STAGE_1_VCS_TOOL_SECTION,
    STAGE_3_MCP_VERIFICATION_SECTION,
)

class PromptBuilder:
    @staticmethod
    def build_branch_review_prompt_with_branch_issues_data(
        pr_metadata: Dict[str, Any],
        batch_number: Optional[int] = None,
        total_batches: Optional[int] = None,
    ) -> str:
        workspace = pr_metadata.get("workspace", "<unknown_workspace>")
        repo = pr_metadata.get("repoSlug", "<unknown_repo>")
        commit_hash = pr_metadata.get("commitHash", "<unknown_commit_hash>")
        branch = pr_metadata.get("branch", "<unknown_branch>")
        # Get and format previous issues data
        previous_issues: List[Dict[str, Any]] = pr_metadata.get("previousCodeAnalysisIssues", [])

        # We need a clean JSON string of the previous issues to inject into the prompt
        previous_issues_json = json.dumps(previous_issues, indent=2, default=str)

        prompt = BRANCH_REVIEW_PROMPT_TEMPLATE.format(
            workspace=workspace,
            repo=repo,
            commit_hash=commit_hash,
            branch=branch,
            previous_issues_json=previous_issues_json
        )

        # Inject batch header when running in batched mode so the LLM knows
        # it only needs to handle a subset of the total issues.
        if batch_number is not None and total_batches is not None and total_batches > 1:
            batch_header = (
                f"\n## BATCH MODE — Batch {batch_number} of {total_batches}\n"
                f"This batch contains {len(previous_issues)} issues out of a larger set.\n"
                f"Process ONLY the issues listed in this batch.  "
                f"Do NOT invent or discover new issues.\n"
            )
            # Insert right after the first line of the template
            prompt = prompt.replace(
                "CRITICAL INSTRUCTIONS FOR BRANCH RECONCILIATION:",
                batch_header + "CRITICAL INSTRUCTIONS FOR BRANCH RECONCILIATION:",
                1,
            )

        return prompt

    @staticmethod
    def build_branch_reconciliation_direct_prompt(
        pr_metadata: Dict[str, Any],
        file_contents: Dict[str, str],
        batch_number: Optional[int] = None,
        total_batches: Optional[int] = None,
        raw_diff: Optional[str] = None,
    ) -> str:
        """
        Build an MCP-free reconciliation prompt with file contents inlined.
        
        Args:
            pr_metadata: Dict with branch, commitHash, previousCodeAnalysisIssues
            file_contents: Map of filePath → full file content
            batch_number: Current batch number (for batched mode)
            total_batches: Total number of batches
            raw_diff: Optional per-file diff context showing recent changes
        """
        branch = pr_metadata.get("branch", "<unknown_branch>")
        commit_hash = pr_metadata.get("commitHash", "<unknown_commit_hash>")
        previous_issues: List[Dict[str, Any]] = pr_metadata.get("previousCodeAnalysisIssues", [])

        previous_issues_json = json.dumps(previous_issues, indent=2, default=str)

        # Build file contents block: each file wrapped in markers
        file_contents_parts = []
        for file_path, content in file_contents.items():
            file_contents_parts.append(
                f"--- FILE: {file_path} ---\n{content}\n--- END FILE: {file_path} ---"
            )
        file_contents_block = "\n\n".join(file_contents_parts) if file_contents_parts else "(No file contents available)"

        # Build recent changes block from diff (Fix 2)
        if raw_diff and raw_diff.strip():
            recent_changes_block = (
                "--- RECENT CHANGES (DIFF) ---\n"
                "The following diff shows what was changed in the most recent commit.\n"
                "Use this to determine if a fix was applied — look for added/removed lines\n"
                "that address the reported issues:\n\n"
                f"{raw_diff}\n"
                "--- END OF RECENT CHANGES ---"
            )
        else:
            recent_changes_block = ""

        prompt = BRANCH_RECONCILIATION_DIRECT_PROMPT_TEMPLATE.format(
            branch=branch,
            commit_hash=commit_hash,
            file_contents_block=file_contents_block,
            previous_issues_json=previous_issues_json,
            recent_changes_block=recent_changes_block,
        )

        # Inject batch header when running in batched mode
        if batch_number is not None and total_batches is not None and total_batches > 1:
            batch_header = (
                f"\n## BATCH MODE — Batch {batch_number} of {total_batches}\n"
                f"This batch contains {len(previous_issues)} issues out of a larger set.\n"
                f"Process ONLY the issues listed in this batch.  "
                f"Do NOT invent or discover new issues.\n\n"
            )
            prompt = batch_header + prompt

        return prompt

    @staticmethod
    def get_additional_instructions() -> str:
        """
        Get additional instructions for the MCP agent focusing on structured JSON output.
        Returns:
            String with additional instructions for the agent
        """
        return ADDITIONAL_INSTRUCTIONS

    @staticmethod
    def build_stage_0_planning_prompt(
        repo_slug: str,
        pr_id: str,
        pr_title: str,
        author: str,
        branch_name: str,
        target_branch: str,
        commit_hash: str,
        changed_files_json: str,
        task_context: str = "No task context available.",
        plugin_context: str = "",
    ) -> str:
        """
        Build prompt for Stage 0: Planning & Prioritization.
        """
        prompt = STAGE_0_PLANNING_PROMPT_TEMPLATE.format(
            repo_slug=repo_slug,
            pr_id=pr_id,
            pr_title=pr_title,
            author=author,
            branch_name=branch_name,
            target_branch=target_branch,
            commit_hash=commit_hash,
            task_context=task_context or "No task context available.",
            changed_files_json=changed_files_json
        )
        if plugin_context:
            prompt += f"\n\n## ANALYSIS PLUGIN EVIDENCE CONSTRAINTS\n{plugin_context}"
        return prompt

    @staticmethod
    def build_stage_1_batch_prompt(
        files: List[Dict[str, str]], # List of {path, diff, type, current_code, focus_areas}
        priority: str,
        project_rules: str = "",
        file_outlines: str = "",
        structural_context: str = "",
        is_incremental: bool = False,
        previous_issues: str = "",
        all_pr_files: List[str] = None,  # All files in this PR for cross-file awareness
        deleted_files: List[str] = None,  # Files being deleted in this PR
        task_context: str = "No task context available.",
        use_mcp_tools: bool = False,
        structural_tools_available: bool = True,
        review_file_tool_available: bool = False,
        target_branch: str = "",
        vcs_workspace: str = "",
        vcs_repo_slug: str = "",
        plugin_context: str = "",
        batch_boundary_context: str = "",
        directory_tool_available: bool = False,
        partial_tool_inventory=None,
        directory_ref: str = "",
    ) -> str:
        """
        Build prompt for Stage 1: Batch File Review.
        In incremental mode, includes previous issues context and focuses on delta changes.
        When use_mcp_tools=True, appends MCP tool instructions.
        """
        files_context = ""
        for i, f in enumerate(files):
            diff_label = "Delta Diff (NEW CHANGES ONLY)" if is_incremental else "Diff"
            files_context += f"""
---
FILE #{i+1}: {f['path']}
Type: {f.get('type', 'MODIFIED')}
Focus Areas: {', '.join(f.get('focus_areas', []))}
Current File Content (post-change):
{f.get('current_code', f.get('old_code', ''))}

{diff_label}:
{f.get('diff', '')}
---
"""
        
        # Add incremental mode instructions if applicable
        incremental_instructions = ""
        if is_incremental:
            incremental_instructions = """
## INCREMENTAL REVIEW MODE
This is a follow-up review after the PR was updated with new commits.
The diff above shows ONLY the changes since the last review - focus on these NEW changes.
For any previous issues listed below, check if they are RESOLVED in the new changes.
"""

        # Add PR-wide file list for cross-batch awareness
        pr_files_context = ""
        if all_pr_files:
            current_batch_files = [f['path'] for f in files]
            other_files = [fp for fp in all_pr_files if fp not in current_batch_files]
            if other_files:
                pr_files_context = f"""
## OTHER FILES IN THIS PR (for cross-file awareness)
This PR also modifies these files (reviewed in other batches):
{chr(10).join('- ' + fp for fp in other_files[:20])}
{'... and ' + str(len(other_files) - 20) + ' more files' if len(other_files) > 20 else ''}
Consider potential interactions with these files when reviewing.
"""

        # Add deleted files section so LLM knows which files are being removed
        deleted_files_context = ""
        if deleted_files:
            deleted_files_context = f"""
## FILES BEING DELETED IN THIS PR
The following files are being DELETED/REMOVED in this PR. Exact proposed-tree
context must omit them; any older target-head reference to them is stale.
Do NOT flag duplication or conflicts with code from these files — the code is being intentionally removed:
{chr(10).join('- ' + fp for fp in deleted_files[:30])}
{'... and ' + str(len(deleted_files) - 30) + ' more' if len(deleted_files) > 30 else ''}
"""

        if plugin_context:
            deleted_files_context += f"""
## ANALYSIS PLUGIN EVIDENCE CONSTRAINTS
{plugin_context}
These rules refine evidence collection only. Report a finding only when supplied code or configuration proves it.
"""

        if structural_context.startswith(
            "RELATION-FIRST PROPOSED-TREE BRIEFING"
        ):
            structural_context_section = f"""RELATION-FIRST STRUCTURAL REVIEW CONTEXT:
{structural_context}

CONTEXT CITATION RULES:
- This bounded capsule is an exact proposed-tree relation map that the host
  loaded before the first model turn. It may include a small number of exact
  related-source windows selected by those relations.
- Use its typed edges and unit IDs to identify precise graph follow-ups. Do not
  repeat the orientation call merely to rediscover the same batch neighborhood.
- A relation is navigation/impact evidence, not proof of a source-level defect;
  verify reportable behavior against supplied or retrieved exact source. Use a
  complete included source window directly instead of rereading the same range.
- Cite a relation only by its exact canonical evidenceId. Bounded absence is not
  proof that code or a relationship is absent."""
        elif structural_context and not use_mcp_tools:
            structural_context_section = f"""RETRIEVED STRUCTURAL REVIEW CONTEXT:
{structural_context}

CONTEXT CITATION RULES:
- The context contains bounded AST/plugin relationships and may contain exact
  related-source windows retrieved before an agent fallback.
- Absence from a bounded context or graph result is not proof that code or a
  relationship is absent.
- Cite actual file paths and lines from exact source when using it.
- If a relationship is unavailable, unrelated, or inconclusive, do not use it
  as proof."""
        elif use_mcp_tools and structural_tools_available:
            structural_context_section = """STRUCTURAL REPOSITORY CONTEXT:
(No structural context is preloaded in agentic mode. Request-bound proposed-tree
tools are available below; choose a focused lookup for a remaining question.)"""
        else:
            structural_context_section = """STRUCTURAL REPOSITORY CONTEXT:
(No structural relation metadata or graph tools are available for this batch.)"""

        prompt = STAGE_1_BATCH_PROMPT_TEMPLATE.format(
            project_rules=project_rules,
            file_outlines=file_outlines if file_outlines else "(No structured parser metadata available for this batch)",
            priority=priority,
            files_context=files_context,
            structural_context_section=structural_context_section,
            incremental_instructions=incremental_instructions,
            previous_issues=previous_issues,
            pr_files_context=pr_files_context,
            deleted_files_context=deleted_files_context,
            task_context=task_context or "No task context available.",
            batch_boundary_context=(
                (batch_boundary_context
                 or "No cross-batch dependency edges were observed in available context.")
                + "\nAvailable relationship coverage may be incomplete; an unlisted edge "
                  "is not proof that no dependency exists."
            ),
            line_number_instructions=CODE_SNIPPET_AND_SCOPE_INSTRUCTIONS,
            issue_deduplication_instructions=ISSUE_DEDUPLICATION_INSTRUCTIONS,
        )

        # Conditionally append MCP tool instructions
        if use_mcp_tools and target_branch:
            if partial_tool_inventory is not None:
                return prompt + ("\nAvailable repository tools: " + ", ".join(partial_tool_inventory)
                    + f"\nRepository: {vcs_workspace}/{vcs_repo_slug}. Target ref: {target_branch}."
                    + "\nUse each tool's declared parameters. Follow named relationships to exact source when needed. "
                    "Continue with supplied evidence when retrieval is incomplete. Cite only returned evidence IDs.")
            if review_file_tool_available:
                branch_file_tool_section = ""
                review_file_tool_section = """
- **getReviewFileContent(workspace, repoSlug, filePath, startLine?, endLine?)**
  — Read the request-bound review tree. It returns authoritative post-change
  source for PR-modified paths, reports deleted paths as absent, and reads
  unchanged paths from the pinned target-head snapshot."""
                review_source_authority = (
                    "Exact proposed-tree source returned by a structural unit or "
                    "source window can be used directly. Use "
                    "getReviewFileContent for code unrepresented by the graph, "
                    "or a concrete source range that was omitted or truncated, "
                    "including a path assigned to "
                    "another Stage 1 batch. It selects proposed source for "
                    "PR-modified paths and the pinned target snapshot for "
                    "unchanged paths. The supplied diff/Current File Content "
                    "and exact proposed-tree source are post-change authority."
                )
            else:
                branch_file_tool_section = """
- **getBranchFileContent(workspace, repoSlug, branch, filePath, startLine?,
  endLine?)** — Read an unchanged file or bounded line window from the pinned
  target head when the changed code raises a concrete context question."""
                review_file_tool_section = """
(This VCS server does not expose a request-scoped proposed-tree file tool.)"""
                review_source_authority = (
                    "For every PR-modified path, the supplied diff and Current "
                    "File Content are the post-change authority available. "
                    "Do not use an older target-head copy to contradict them or "
                    "to infer the current content of a changed path from another "
                    "batch."
                )
            tool_section = (
                STAGE_1_MCP_TOOL_SECTION
                if structural_tools_available
                else STAGE_1_VCS_TOOL_SECTION
            )
            prompt += tool_section.format(
                target_branch=target_branch,
                workspace=vcs_workspace,
                repo_slug=vcs_repo_slug,
                branch_file_tool_section=branch_file_tool_section,
                review_file_tool_section=review_file_tool_section,
                review_source_authority=review_source_authority,
                batch_paths=json.dumps(
                    [str(file.get("path") or "") for file in files],
                    ensure_ascii=False,
                    separators=(",", ":"),
                ),
            )
            if directory_tool_available:
                prompt += (
                    "\nRepository path discovery: getDirectoryByPath(workspace="
                    f"{vcs_workspace}, projectKey={vcs_repo_slug}, branch={directory_ref or target_branch}, dirPath=...) "
                    "lists one directory (use an empty dirPath for the root). For a missing or guessed path, "
                    "list its parent and follow a plausible child, including package index files, before "
                    "concluding source is unavailable. In a request-bound local review, listings include "
                    "proposed additions and omit deleted files. Read the discovered file with "
                    + ("getReviewFileContent. " if review_file_tool_available else "getBranchFileContent. ")
                    + "Listings can be truncated; neither a failed guessed read nor an incomplete listing proves "
                    "absence of a dependency. Limit discovery to directories relevant to the changed code.\n"
                )

        return prompt

    @staticmethod
    def build_stage_2_cross_file_prompt(
        repo_slug: str,
        pr_title: str,
        commit_hash: str,
        stage_1_findings_json: str,
        architecture_context: str,
        migrations: str,
        cross_file_concerns: List[str],
        project_rules: str = "",
        task_context: str = "No task context available.",
        task_history_context: str = "No prior task history available.",
        pr_change_summary: str = "No PR-wide change summary available.",
        incremental_delta_summary: str = "Full review scope.",
    ) -> str:
        """
        Build prompt for Stage 2: Cross-File & Architectural Review.
        ``project_rules`` is a compact digest of custom project rules
        (titles + types only) so Stage 2 can respect ENFORCE/SUPPRESS at
        the architectural level.
        """
        concerns_text = "\n".join([f"- {c}" for c in cross_file_concerns])

        # Build a compact digest for Stage 2 (titles + types only)
        project_rules_digest = ""
        if project_rules:
            project_rules_digest = (
                "Custom Project Rules (apply at architectural level too):\n"
                + project_rules
            )
        
        return STAGE_2_CROSS_FILE_PROMPT_TEMPLATE.format(
            repo_slug=repo_slug,
            pr_title=pr_title,
            commit_hash=commit_hash,
            concerns_text=concerns_text,
            task_context=task_context or "No task context available.",
            task_history_context=task_history_context or "No prior task history available.",
            pr_change_summary=pr_change_summary or "No PR-wide change summary available.",
            incremental_delta_summary=(
                incremental_delta_summary or "No current review-scope summary available."
            ),
            stage_1_findings_json=stage_1_findings_json,
            architecture_context=architecture_context,
            migrations=migrations,
            project_rules_digest=project_rules_digest
        )

    @staticmethod
    def build_stage_3_aggregation_prompt(
        repo_slug: str,
        pr_id: str,
        author: str,
        pr_title: str,
        total_files: int,
        additions: int,
        deletions: int,
        stage_0_plan: str,
        stage_1_issues_json: str,
        stage_2_findings_json: str,
        recommendation: str,
        incremental_context: str = "",
        task_context: str = "No task context available.",
        use_mcp_tools: bool = False,
        review_revision: str = "",
        mcp_local_only: bool = False,
    ) -> str:
        """
        Build prompt for Stage 3: Aggregation & Final Report.
        When use_mcp_tools=True, appends MCP verification instructions.
        """
        prompt = STAGE_3_AGGREGATION_PROMPT_TEMPLATE.format(
            repo_slug=repo_slug,
            pr_id=pr_id,
            author=author,
            pr_title=pr_title,
            total_files=total_files,
            additions=additions,
            deletions=deletions,
            stage_0_plan=stage_0_plan,
            stage_1_issues_json=stage_1_issues_json,
            stage_2_findings_json=stage_2_findings_json,
            recommendation=recommendation,
            incremental_context=incremental_context,
            task_context=task_context or "No task context available.",
        )

        # Conditionally append MCP verification instructions
        if use_mcp_tools and review_revision:
            from service.review.orchestrator.mcp_tool_executor import McpToolExecutor
            max_calls = McpToolExecutor.STAGE_CONFIG["stage_3"]["max_calls"]
            prompt += STAGE_3_MCP_VERIFICATION_SECTION.format(
                max_calls=max_calls,
                review_revision=review_revision,
                pr_id=pr_id,
                stage_3_file_tool=(
                    "- **getReviewFileContent(filePath, verificationId)** — "
                    "Read an anchor-centred source window from the exact "
                    "request-staged proposed PR tree"
                    if mcp_local_only
                    else (
                        "- **getBranchFileContent(filePath, verificationId)** — "
                        "Read an anchor-centred source window; the host supplies "
                        "the exact reviewed commit"
                    )
                ),
                stage_3_provider_tools=(
                    "Provider pull-request tools are disabled for this "
                    "local-only review."
                    if mcp_local_only
                    else (
                        "- **getPullRequestComments(pullRequestId)** — Read PR "
                        "comments for additional context"
                    )
                ),
            )

        return prompt
