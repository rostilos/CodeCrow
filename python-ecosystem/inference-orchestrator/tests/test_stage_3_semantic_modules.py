"""Focused boundaries for Stage 3 semantic packing and synthesis modules."""

from types import SimpleNamespace

import pytest

from service.review.orchestrator import stage_3_aggregation
from service.review.orchestrator import stage_3_semantic_packing
from service.review.orchestrator.stage_3_semantic_packing import (
    _Stage3PromptContext,
    _Stage3PromptShard,
)
from service.review.orchestrator.stage_3_synthesis import (
    Stage3SynthesisRuntime,
    synthesize_stage_3_results,
)


def test_facade_reexports_historical_semantic_packing_helpers() -> None:
    assert (
        stage_3_aggregation._Stage3PromptContext
        is stage_3_semantic_packing._Stage3PromptContext
    )
    assert (
        stage_3_aggregation._plan_semantic_records
        is stage_3_semantic_packing._plan_semantic_records
    )
    assert (
        stage_3_aggregation._dependency_aware_stage_3_units
        is stage_3_semantic_packing._dependency_aware_stage_3_units
    )
    assert (
        stage_3_aggregation._build_stage_3_prompt_shards
        is stage_3_semantic_packing._build_stage_3_prompt_shards
    )


@pytest.mark.parametrize("last_size, omitted", [(3000, 0), (12000, 1)])
def test_overflow_reuses_space_only_if_the_whole_mcp_prompt_fits(last_size, omitted):
    packing = stage_3_semantic_packing
    issues = {
        str(i): SimpleNamespace(id=str(i), file=f"{i}.py", codeSnippet="x" * size)
        for i, size in enumerate((4000, 14500, last_size))
    }
    shards = packing._build_stage_3_prompt_shards(
        context=_Stage3PromptContext(
            "repo", "42", "dev", "pr", 3, 1, 2, "APPROVE", "", True, "sha", "",
        ),
        complete_plan_summary="", complete_stage_1_json="a" * 70000,
        complete_stage_2_json="{}", complete_task_context="", plan=SimpleNamespace(),
        issue_by_verification_id=issues,
        prior_support={"0": {"reason": "seen", "supportingEvidence": []}},
        token_budget=11000, max_children=2,
    )
    assert len(shards) == 2
    assert shards[-1].omitted_verification_count == omitted
    assert shards[0].use_mcp_tools == (not omitted)
    assert shards[0].verification_ids == (() if omitted else ("2",))
    assert shards[1].verification_ids == ("1",)
    assert "stage_1:0" in shards[0].record_keys
    assert all(packing._estimated_prompt_tokens(
        shard.prompt, use_mcp_tools=shard.use_mcp_tools,
    ) <= 11000 for shard in shards)


@pytest.mark.asyncio(loop_scope="function")
async def test_synthesis_uses_its_typed_report_runtime() -> None:
    captured_prompts = []

    async def invoke_report(
        _llm,
        prompt,
        fallback_llm=None,
        allow_retry=True,
    ):
        assert fallback_llm == "fallback"
        assert allow_retry is True
        captured_prompts.append(prompt)
        return {"report": "integrated report"}

    context = _Stage3PromptContext(
        repo_slug="repo",
        pr_id="42",
        author="dev",
        pr_title="Semantic synthesis",
        total_files=2,
        additions=10,
        deletions=2,
        recommendation="REQUEST_CHANGES",
        incremental_context="",
        use_mcp_tools=False,
        review_revision="commit-sha",
        issue_inventory="Global active issue count: 2",
    )
    shards = [
        _Stage3PromptShard(
            prompt="source-a",
            record_keys=("stage_1:issue_0",),
            verification_ids=("issue_0",),
            use_mcp_tools=False,
        ),
        _Stage3PromptShard(
            prompt="source-b",
            record_keys=("stage_1:issue_1",),
            verification_ids=("issue_1",),
            use_mcp_tools=False,
        ),
    ]
    results = [
        {
            "report": "memo-a",
            "dismissed_issue_keys": ["issue_0"],
        },
        {
            "report": "memo-b",
            "dismissed_issue_keys": ["issue_1", "issue_0"],
        },
    ]

    result = await synthesize_stage_3_results(
        object(),
        context=context,
        input_results=results,
        input_shards=shards,
        token_budget=60_000,
        runtime=Stage3SynthesisRuntime(report_invoker=invoke_report),
        fallback_llm="fallback",
    )

    assert result["report"] == "integrated report"
    assert result["dismissed_issue_keys"] == ["issue_0", "issue_1"]
    assert len(result["_synthesis_provenance"]) == 1
    assert len(captured_prompts) == 1
    assert "memo-a" in captured_prompts[0]
    assert "memo-b" in captured_prompts[0]
