"""Offline payload checks in a fresh process, outside the unit suite's SDK stubs."""
import json
from unittest.mock import patch
from llm.reasoning_policy import ReasoningEffort, reasoning_request_kwargs


def test_no_automatic_custom_effort_and_no_internal_parameters_on_wire():
    from llm.llm_factory import LLMFactory
    settings = {"codecrow_reasoning": {"exploration": "xhigh", "qa": "medium"},
                "extra_body": {"top_k": 10}}
    llm = LLMFactory.create_llm("custom", "openai_compatible", "offline-key",
                                ai_base_url="https://offline.example/v1", ai_custom_parameters=settings)
    assert reasoning_request_kwargs(llm, ReasoningEffort.LOW, task="command") == {}
    assert reasoning_request_kwargs(llm, None, task="qa") == {"reasoning_effort": "medium"}
    kwargs = reasoning_request_kwargs(llm, ReasoningEffort.LOW, task="exploration")
    wire = llm._get_request_payload("offline test", **kwargs)
    assert wire["reasoning_effort"] == "xhigh"
    assert wire["extra_body"]["top_k"] == 10
    assert "codecrow_reasoning" not in json.dumps(wire, default=str)
    assert settings["codecrow_reasoning"]["exploration"] == "xhigh"


def test_selected_effort_reaches_native_sdk_without_inference(provider, model, expected):
    from llm.llm_factory import LLMFactory
    llm = LLMFactory.create_llm(model, provider, "offline-key",
                                ai_custom_parameters={"codecrow_reasoning": {"verification": expected}})
    kwargs = reasoning_request_kwargs(llm, ReasoningEffort.LOW, task="verification")
    if provider in ("google", "google_vertex"):
        assert llm._prepare_params(stop=None, **kwargs).thinking_config.thinking_level.value.lower() == expected
        return
    wire = llm._get_request_payload("offline test", **kwargs)
    if provider == "openrouter":
        assert wire["extra_body"]["reasoning"]["effort"] == expected
    elif provider == "anthropic":
        assert wire["output_config"]["effort"] == expected
    else:
        assert wire["reasoning_effort"] == expected
    assert "codecrow_reasoning" not in json.dumps(wire, default=str)

with patch("socket.getaddrinfo", return_value=[(2, 1, 6, "", ("93.184.216.34", 443))]):
    test_no_automatic_custom_effort_and_no_internal_parameters_on_wire()
for case in [
    ("anthropic", "claude-opus-4-6", "max"),
    ("openai", "gpt-5.2", "xhigh"),
    ("openrouter", "vendor/model", "high"),
    ("google", "gemini-3.1-pro-preview", "medium"),
    ("google_vertex", "gemini-3.1-pro-preview", "high"),
]:
    test_selected_effort_reaches_native_sdk_without_inference(*case)
