import json
from types import SimpleNamespace
from unittest.mock import MagicMock

import pytest

from llm.reasoning_policy import ReasoningEffort, reasoning_request_kwargs, review_output_token_limit
from model.multi_stage import (
    CrossFileAnalysisResult,
    FileGroup,
    FileReviewBatchOutput,
    FileReviewOutput,
    ReviewFile,
    ReviewPlan,
)
from service.review.orchestrator.json_utils import parse_llm_response
from service.review.orchestrator.stage_0_planning import execute_stage_0_planning
from service.review.orchestrator.stage_1_file_review import _invoke_stage_1_batch_llm
from service.review.orchestrator.stage_2_cross_file import _invoke_stage_2_llm
from service.review.orchestrator.stage_2_cross_file import (
    STAGE2_MAX_OUTPUT_TOKENS,
)
from service.review.orchestrator.stage_3_aggregation import _invoke_stage_3_report
from service.review.orchestrator.verification_agent import _run_verification_tool_loop


class ChatOpenRouter:
    """Small provider-shaped test double that records invocation kwargs."""

    def __init__(self, responses, *, extra_body=None, max_tokens=None):
        self.responses = list(responses)
        self.extra_body = extra_body
        self.max_tokens = max_tokens
        self.calls = []

    def with_structured_output(self, _schema):
        return self

    def bind_tools(self, _tools):
        return self

    async def ainvoke(self, input_data, **kwargs):
        self.calls.append((input_data, kwargs))
        response = self.responses.pop(0)
        if isinstance(response, BaseException):
            raise response
        return response


def _effort(call):
    return call[1]["extra_body"]["reasoning"]["effort"]


@pytest.mark.parametrize("configured,expected", [(None, 131_072), (4096, 4096), (262_144, 262_144)])
@pytest.mark.parametrize("wrapped", [False, True])
def test_review_budget_honors_explicit_limits_and_deepseek_default(configured, expected, wrapped):
    llm = ChatOpenRouter([], max_tokens=configured)
    llm.model_name = 'deepseek/deepseek-v4.1-flash-1017'
    if wrapped:
        llm = SimpleNamespace(__codecrow_delegate__=llm)
    assert review_output_token_limit(llm) == expected


def test_review_budget_preserves_other_provider_defaults_and_configuration():
    assert review_output_token_limit(ChatOpenRouter([])) == 16_384
    assert review_output_token_limit(SimpleNamespace(max_output_tokens=262_144)) == 262_144
    assert review_output_token_limit(SimpleNamespace(max_output_tokens=2048)) == 2048
    assert review_output_token_limit(SimpleNamespace(max_tokens=True)) == 16_384


@pytest.mark.asyncio(loop_scope="function")
@pytest.mark.parametrize("configured,expected", [(None, 131_072), (4096, 4096), (262_144, 262_144)])
@pytest.mark.parametrize("raw", [False, True])
async def test_deepseek_review_paths_use_increased_or_explicit_output_budget(configured, expected, raw):
    batch = FileReviewBatchOutput(reviews=[FileReviewOutput(file='src/a.py', analysis_summary='checked')])
    cross = CrossFileAnalysisResult(pr_risk_level='LOW', cross_file_issues=[], pr_recommendation='PASS', confidence='HIGH')
    for value in [batch, cross]:
        llm = ChatOpenRouter([SimpleNamespace(content=value.model_dump_json()) if raw else value], max_tokens=configured)
        llm.model_name = 'deepseek/deepseek-v4.1-flash-1017'
        if value is batch:
            assert await _invoke_stage_1_batch_llm(llm, 'review', ['src/a.py'], force_unstructured=raw) == []
        else:
            assert await _invoke_stage_2_llm(llm, 'review', 'budget-check', force_unstructured=raw) == cross
        assert len(llm.calls) == 1
        assert llm.calls[0][1]['max_tokens'] == expected


def test_reasoning_kwargs_are_openrouter_only_and_preserve_other_extra_body():
    configured = {
        "provider": {"order": ["DeepInfra"]},
        "reasoning": {"max_tokens": 1234, "exclude": True},
    }
    llm = ChatOpenRouter([], extra_body=configured)

    kwargs = reasoning_request_kwargs(llm, ReasoningEffort.LOW)

    assert kwargs == {
        "extra_body": {
            "provider": {"order": ["DeepInfra"]},
            "reasoning": {"effort": "low"},
        }
    }
    assert configured["reasoning"] == {"max_tokens": 1234, "exclude": True}
    assert reasoning_request_kwargs(MagicMock(), ReasoningEffort.HIGH) == {}

    wrapped = SimpleNamespace(__codecrow_delegate__=llm)
    assert reasoning_request_kwargs(wrapped, ReasoningEffort.NONE) == {
        "extra_body": {
            "provider": {"order": ["DeepInfra"]},
            "reasoning": {"effort": "none"},
        }
    }


def test_recovery_replaces_both_configured_reasoning_fields():
    llm = ChatOpenRouter([], extra_body={"reasoning": {"effort": "high"}, "reasoning_effort": "high"})
    llm.reasoning_effort = "high"
    kwargs = reasoning_request_kwargs(llm, ReasoningEffort.NONE)
    assert kwargs == {"reasoning_effort": "none", "extra_body": {"reasoning": {"effort": "none"}, "reasoning_effort": "none"}}
    assert llm.reasoning_effort == "high" and llm.extra_body["reasoning"]["effort"] == "high"


@pytest.mark.asyncio(loop_scope="function")
@pytest.mark.parametrize("raw", [False, True])
async def test_stage_one_direct_recovery_honors_lower_output_cap(raw):
    batch = FileReviewBatchOutput(reviews=[FileReviewOutput(file="src/a.py", analysis_summary="clean", issues=[], confidence="HIGH")])
    llm = ChatOpenRouter([SimpleNamespace(content=batch.model_dump_json()) if raw else batch], max_tokens=4096)
    assert await _invoke_stage_1_batch_llm(llm, "review", ["src/a.py"], force_unstructured=raw) == []
    assert llm.calls[0][1]["max_tokens"] == 4096


@pytest.mark.asyncio(loop_scope="function")
@pytest.mark.parametrize("name,effort", [("deepseek/deepseek-v4.1-flash-1017", "none"), ("deepseek/deepseek-v3.2", "low")])
async def test_stage_one_deepseek_direct_completion_preserves_primary_configuration(name, effort):
    batch = FileReviewBatchOutput(reviews=[FileReviewOutput(file="a.py", analysis_summary="checked", issues=[])])
    llm = ChatOpenRouter([batch], extra_body={"reasoning": {"effort": "high"}})
    llm.model_name = name
    llm.reasoning_effort = "high"
    assert await _invoke_stage_1_batch_llm(llm, "review", ["a.py"]) == []
    assert _effort(llm.calls[0]) == effort
    assert llm.calls[0][1]["reasoning_effort"] == effort
    assert llm.reasoning_effort == "high" and llm.extra_body["reasoning"]["effort"] == "high"


@pytest.mark.asyncio(loop_scope="function")
async def test_stage_0_and_stage_1_use_low_reasoning_for_structured_analysis():
    plan = ReviewPlan(
        analysis_summary="plan",
        file_groups=[
            FileGroup(
                group_id="group",
                priority="HIGH",
                rationale="changed code",
                files=[ReviewFile(path="src/a.py")],
            )
        ],
    )
    stage_0_llm = ChatOpenRouter([plan])
    request = MagicMock()
    request.changedFiles = ["src/a.py"]
    request.deletedFiles = []
    request.prTitle = "PR"
    request.prAuthor = "author"
    request.sourceBranchName = "feature"
    request.targetBranchName = "main"
    request.currentCommitHash = "a" * 40
    request.commitHash = "a" * 40
    request.taskContext = None
    request.projectCapabilities = None

    assert await execute_stage_0_planning(stage_0_llm, request) == plan
    assert _effort(stage_0_llm.calls[0]) == "low"

    batch = FileReviewBatchOutput(
        reviews=[
            FileReviewOutput(
                file="src/a.py",
                analysis_summary="clean",
                issues=[],
                confidence="HIGH",
            )
        ]
    )
    stage_1_llm = ChatOpenRouter([batch])
    assert await _invoke_stage_1_batch_llm(
        stage_1_llm,
        "review prompt",
        ["src/a.py"],
    ) == []
    assert _effort(stage_1_llm.calls[0]) == "low"


@pytest.mark.asyncio(loop_scope="function")
@pytest.mark.parametrize("configured,expected", [(None, "low"), ("high", "high"), ("none", "none")])
async def test_cross_file_uses_analysis_effort_and_verification_stays_high(configured, expected):
    cross_file = CrossFileAnalysisResult(
        pr_risk_level="LOW",
        cross_file_issues=[],
        pr_recommendation="approve",
        confidence="HIGH",
    )
    stage_2_llm = ChatOpenRouter([cross_file], extra_body={"reasoning": {"effort": configured}})

    assert await _invoke_stage_2_llm(stage_2_llm, "cross-file prompt", "test") == cross_file
    assert _effort(stage_2_llm.calls[0]) == expected
    assert stage_2_llm.calls[0][1]["max_tokens"] == (
        STAGE2_MAX_OUTPUT_TOKENS
    )

    verification_llm = ChatOpenRouter([
        SimpleNamespace(content='{"issue_ids_to_drop": []}', tool_calls=[]),
    ])
    result = await _run_verification_tool_loop(
        verification_llm,
        "verification prompt",
    )
    assert result.issue_ids_to_drop == []
    assert _effort(verification_llm.calls[0]) == "high"


@pytest.mark.asyncio(loop_scope="function")
async def test_cross_file_respects_lower_provider_output_cap():
    result = CrossFileAnalysisResult(
        pr_risk_level="LOW",
        cross_file_issues=[],
        pr_recommendation="PASS",
        confidence="HIGH",
    )
    structured_llm = ChatOpenRouter([result], max_tokens=4096)

    assert await _invoke_stage_2_llm(
        structured_llm,
        "cross-file prompt",
        "provider-cap",
    ) == result
    assert structured_llm.calls[0][1]["max_tokens"] == 4096

    raw_llm = ChatOpenRouter([
        SimpleNamespace(content=result.model_dump_json()),
    ], max_tokens=4096)
    assert await _invoke_stage_2_llm(
        raw_llm,
        "cross-file prompt",
        "provider-cap-recovery",
        force_unstructured=True,
    ) == result
    assert raw_llm.calls[0][1]["max_tokens"] == 4096


@pytest.mark.asyncio(loop_scope="function")
async def test_cross_file_google_recovery_uses_canonical_lower_output_cap():
    result = CrossFileAnalysisResult(
        pr_risk_level="LOW",
        cross_file_issues=[],
        pr_recommendation="PASS",
        confidence="HIGH",
    )

    class ChatGoogleGenerativeAI:
        def __init__(self):
            self.max_output_tokens = 2048
            self.calls = []

        async def ainvoke(self, prompt, **kwargs):
            self.calls.append((prompt, kwargs))
            return SimpleNamespace(content=result.model_dump_json())

    llm = ChatGoogleGenerativeAI()

    assert await _invoke_stage_2_llm(
        llm,
        "cross-file prompt",
        "google-recovery",
        force_unstructured=True,
    ) == result
    assert llm.calls == [(
        "cross-file prompt",
        {"max_output_tokens": 2048},
    )]


@pytest.mark.asyncio(loop_scope="function")
async def test_report_uses_low_but_json_extraction_uses_no_reasoning():
    report_llm = ChatOpenRouter([SimpleNamespace(content="report")])
    assert await _invoke_stage_3_report(report_llm, "report prompt") == {
        "report": "report",
        "dismissed_issue_ids": [],
    }
    assert _effort(report_llm.calls[0]) == "low"

    repaired_plan = ReviewPlan(
        analysis_summary="repaired",
        file_groups=[],
    )
    parser_llm = ChatOpenRouter([repaired_plan])
    assert await parse_llm_response("not json", ReviewPlan, parser_llm) == repaired_plan
    assert _effort(parser_llm.calls[0]) == "none"


@pytest.mark.asyncio(loop_scope="function")
async def test_direct_output_recoveries_disable_reasoning():
    stage_1_llm = ChatOpenRouter([
        SimpleNamespace(content=json.dumps({
            "reviews": [{
                "file": "src/a.py",
                "analysis_summary": "clean",
                "issues": [],
                "confidence": "HIGH",
                "note": "",
            }],
        })),
    ])
    assert await _invoke_stage_1_batch_llm(
        stage_1_llm,
        "review prompt",
        ["src/a.py"],
        label="direct-output recovery",
        force_unstructured=True,
    ) == []
    assert _effort(stage_1_llm.calls[0]) == "none"

    stage_2_llm = ChatOpenRouter([
        SimpleNamespace(content=CrossFileAnalysisResult(
            pr_risk_level="LOW",
            cross_file_issues=[],
            pr_recommendation="PASS",
            confidence="HIGH",
        ).model_dump_json()),
    ])
    stage_2_result = await _invoke_stage_2_llm(
        stage_2_llm,
        "cross-file prompt",
        "direct-output recovery",
        force_unstructured=True,
    )
    assert stage_2_result is not None
    assert _effort(stage_2_llm.calls[0]) == "none"
    assert stage_2_llm.calls[0][1]["max_tokens"] == (
        STAGE2_MAX_OUTPUT_TOKENS
    )

    report_llm = ChatOpenRouter([
        SimpleNamespace(
            content="",
            response_metadata={"finish_reason": "max_tokens"},
        ),
        SimpleNamespace(
            content="recovered report",
            response_metadata={"finish_reason": "stop"},
        ),
    ])
    assert await _invoke_stage_3_report(
        report_llm,
        "report prompt",
        fallback_llm=report_llm,
    ) == {
        "report": "recovered report",
        "dismissed_issue_ids": [],
    }
    assert _effort(report_llm.calls[0]) == "low"
    assert _effort(report_llm.calls[1]) == "none"


def test_compatible_endpoint_with_configured_effort_uses_invocation_effort():
    model = type("ChatOpenAI", (), {"reasoning_effort": "high"})()
    assert reasoning_request_kwargs(model, ReasoningEffort.MEDIUM) == {"reasoning_effort": "medium"}
    assert reasoning_request_kwargs(model, ReasoningEffort.NONE) == {"reasoning_effort": "none"}
    assert model.reasoning_effort == "high"


def test_project_policy_replaces_only_selected_tasks_and_survives_delegate():
    llm = ChatOpenRouter([], extra_body={"provider": {"only": ["locked"]}})
    llm._codecrow_reasoning = {"exploration": "xhigh", "synthesis": "low", "repair": "none"}
    wrapped = SimpleNamespace(__codecrow_delegate__=llm)
    for task, expected in [("exploration", "xhigh"), ("synthesis", "low"), ("repair", "none")]:
        kwargs = reasoning_request_kwargs(wrapped, ReasoningEffort.MEDIUM, task=task)
        assert kwargs == {"extra_body": {"provider": {"only": ["locked"]}, "reasoning": {"effort": expected}}}
    assert llm.extra_body == {"provider": {"only": ["locked"]}}
    llm._codecrow_reasoning = {}
    assert reasoning_request_kwargs(wrapped, ReasoningEffort.MEDIUM, task="exploration") == {}


def test_policy_reaches_installed_provider_sdks_offline():
    import os
    from pathlib import Path
    import subprocess
    import sys

    tests = Path(__file__).parent
    subprocess.run(
        [sys.executable, str(tests / "fixtures/reasoning_settings.py")],
        env={**os.environ, "PYTHONPATH": str(tests.parent / "src")}, check=True, timeout=30,
    )
