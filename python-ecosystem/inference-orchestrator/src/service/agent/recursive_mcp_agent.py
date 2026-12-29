"""MCP agent variant with bounded exploration and structured completion."""
from llm.reasoning_policy import ReasoningEffort, reasoning_request_kwargs
from service.review.execution_scheduler import invoke_review_model
from service.review.inference_usage import record_compute_decision

import asyncio
import json
import logging
import os
from collections.abc import Awaitable, Callable, Mapping, Sequence
from types import UnionType
from typing import Annotated, Any, NotRequired, Union, get_args, get_origin
from uuid import uuid4

from langchain.agents import create_agent
from langchain.agents.middleware import (
    AgentMiddleware,
    ModelCallLimitMiddleware,
    hook_config,
)
from langchain.agents.middleware.types import (
    AgentState,
    ModelRequest,
    ModelResponse,
    PrivateStateAttr,
)
from langchain.agents.structured_output import OutputToolBinding, ToolStrategy
from langchain_core.language_models.chat_models import BaseChatModel
from langchain_core.messages import AIMessage, HumanMessage, RemoveMessage, SystemMessage, ToolMessage
from langchain_core.tools import BaseTool
from langchain_core.utils.function_calling import convert_to_openai_tool
from langgraph.channels import UntrackedValue
from utils.mcp_runtime import configure_mcp_runtime

configure_mcp_runtime()

from mcp_use import MCPAgent
from mcp_use.agents.middleware import tool_error_handler
from pydantic import BaseModel

from service.agent.evidence_acquisition import EvidenceAcquisitionMiddleware
from service.agent.models import reject_mcp_use_model_call_limit_output
from utils.llm_delegate import llm_class_names, unwrap_llm_delegate
from utils.llm_response import extract_llm_response_text


logger = logging.getLogger(__name__)


# Avoid duplicate mcp_use log propagation when several prompt agents share a
# client. Keep the existing log format used by the inference orchestrator.
mcp_logger = logging.getLogger("mcp_use")
mcp_logger.propagate = False
if not mcp_logger.handlers:
    handler = logging.StreamHandler()
    formatter = logging.Formatter(
        "%(asctime)s - %(name)s - %(levelname)s - %(message)s"
    )
    handler.setFormatter(formatter)
    mcp_logger.addHandler(handler)


_FINAL_RESPONSE_INSTRUCTION = (
    "Repository exploration is complete. Do not request more repository or "
    "retrieval tools. Return the final answer now through the required response "
    "format, following the original request's completeness requirements. Use "
    "only the conversation and tool results already available."
)
_INITIAL_REQUIRED_TOOL_METADATA_KEY = "codecrow_initial_required_tool"


class FinalResponseReserveState(AgentState):
    """Private per-run marker for the first terminal synthesis call."""

    agent_final_response_start_call: NotRequired[
        Annotated[int, UntrackedValue, PrivateStateAttr]
    ]


def agent_model_call_limit(
        exploration_model_calls: int,
        *,
        structured_output: bool,
) -> int:
    """Return the hard call ceiling without charging synthesis to exploration."""
    return exploration_model_calls + (2 if structured_output else 1)


def agent_graph_recursion_limit(exploration_model_calls: int, *, structured_output: bool) -> int:
    """Allow graph hooks and tool nodes to run within the independent model-call limit."""
    turns = agent_model_call_limit(exploration_model_calls, structured_output=structured_output)
    return max(50, 6 * turns)


def _supports_parallel_tool_control(model: Any) -> bool:
    """Return whether the selected adapter safely accepts the control."""

    class_names = llm_class_names(model)
    # OpenRouter routes may support tools without advertising this optional control.
    if "ChatOpenRouter" in class_names:
        return False
    if "ChatAnthropic" in class_names:
        return True
    if "ChatOpenAI" not in class_names:
        return False

    # LLMFactory also uses ChatOpenAI for arbitrary OpenAI-compatible servers.
    # Those servers do not uniformly implement parallel_tool_calls. Apply the
    # control to OpenAI itself, while provider-specific subclasses above retain
    # their explicit behavior.
    delegate = unwrap_llm_delegate(model)
    base_url = getattr(delegate, "openai_api_base", None)
    if base_url is None:
        return True
    normalized_base_url = str(base_url).rstrip("/").casefold()
    return normalized_base_url in {
        "https://api.openai.com",
        "https://api.openai.com/v1",
    }


def _openrouter_model_settings(
        model: Any,
        model_settings: Mapping[str, Any],
) -> dict[str, Any]:
    """Merge configured OpenRouter options without imposing strict routing.

    Some tool-capable routes do not advertise optional controls such as
    temperature or parallel_tool_calls. Requiring every parameter would exclude
    those routes before the model can call a repository tool. Explicit provider
    preferences remain authoritative, including an explicitly configured
    require_parameters value.
    """
    settings = dict(model_settings)
    if "ChatOpenRouter" not in llm_class_names(model):
        return settings

    delegate = unwrap_llm_delegate(model)
    configured_model_extra_body = getattr(delegate, "extra_body", None)
    extra_body = (
        dict(configured_model_extra_body)
        if isinstance(configured_model_extra_body, Mapping)
        else {}
    )
    configured_extra_body = settings.get("extra_body")
    request_extra_body = (
        dict(configured_extra_body)
        if isinstance(configured_extra_body, Mapping)
        else {}
    )
    configured_provider = extra_body.get("provider")
    provider = (
        dict(configured_provider)
        if isinstance(configured_provider, Mapping)
        else {}
    )
    request_provider = request_extra_body.pop("provider", None)
    if isinstance(request_provider, Mapping):
        provider.update(request_provider)
    extra_body.update(request_extra_body)
    if provider:
        extra_body["provider"] = provider
    settings["extra_body"] = extra_body
    return settings


def _tool_name(tool: Any) -> str | None:
    if isinstance(tool, dict):
        direct_name = tool.get("name")
        if isinstance(direct_name, str):
            return direct_name
        function = tool.get("function")
        if isinstance(function, dict):
            function_name = function.get("name")
            if isinstance(function_name, str):
                return function_name
        return None
    name = getattr(tool, "name", None)
    return name if isinstance(name, str) else None


def _is_ai_message(message: Any) -> bool:
    """Keep the runtime type check tolerant of lightweight test adapters."""
    try:
        return isinstance(message, AIMessage)
    except TypeError:
        return False


def _single_structured_output_tool_name(
        response_format: ToolStrategy,
) -> str | None:
    """Return the one schema-tool name that can be required safely."""
    schema_specs = getattr(response_format, "schema_specs", None)
    if schema_specs is not None:
        try:
            specs = list(schema_specs)
        except TypeError:
            return None
        if len(specs) != 1:
            return None
        name = getattr(specs[0], "name", None)
        return name if isinstance(name, str) and name else None

    # LangChain 1.x exposes ``schema_specs``. Keep the small fallback for the
    # class-shaped test boundary and compatible ToolStrategy implementations.
    name = getattr(getattr(response_format, "schema", None), "__name__", None)
    return name if isinstance(name, str) and name else None


class MuseToolMiddleware(AgentMiddleware):
    """Serialize MCP execution within one agent, without limiting other reviews."""

    def __init__(self):
        super().__init__()
        self._lock = asyncio.Lock()

    async def awrap_tool_call(self, request, handler):
        async with self._lock:
            return await handler(request)

    async def awrap_model_call(self, request, handler):
        response = await handler(request)
        if not isinstance(request.response_format, ToolStrategy):
            return response
        terminal = _single_structured_output_tool_name(request.response_format)
        for message in response.result:
            if not isinstance(message, AIMessage) or len(message.tool_calls) < 2:
                continue
            reads = [call for call in message.tool_calls if call["name"] != terminal]
            if reads and len(reads) < len(message.tool_calls):
                # A proposed answer cannot account for reads from the same turn.
                logger.info("Muse deferred a mixed terminal response until MCP results arrive")
                return ModelResponse(result=[message.model_copy(update={"tool_calls": reads, "content": ""})])
        return response


class InitialRequiredToolMiddleware(AgentMiddleware):
    """Require the first tool while keeping the advertised inventory stable."""

    def __init__(self, *, tool_name: str):
        super().__init__()
        self._tool_name = tool_name

    def _required_tool_was_requested(self, messages: Sequence[Any]) -> bool:
        return any(
            _tool_name(tool_call) == self._tool_name
            for message in messages
            for tool_call in (getattr(message, "tool_calls", None) or ())
        )

    def _prepare_request(self, request: ModelRequest) -> ModelRequest:
        if self._required_tool_was_requested(request.messages):
            return request

        selected_tools = [
            tool
            for tool in request.tools
            if _tool_name(tool) == self._tool_name
        ]
        if not selected_tools:
            # AgentExecutionService validates the selected inventory before the
            # graph is built. Keep the middleware fail-open for direct users and
            # for a final-response middleware that has deliberately removed tools.
            return request

        logger.info(
            "MCP agent requiring initial tool: %s",
            self._tool_name,
        )
        tools = request.tools
        response_format = request.response_format
        if isinstance(response_format, ToolStrategy):
            # ToolStrategy overwrites named choices with "any"; retain its exact declarations explicitly.
            tools = [*tools, *(convert_to_openai_tool(OutputToolBinding.from_schema_spec(spec).tool)
                              for spec in response_format.schema_specs)]
            response_format = None
        return request.override(
            tools=tools,
            tool_choice=self._tool_name,
            response_format=response_format,
        )

    def _mark_narrowed_response(self, response: Any) -> Any:
        """Mark the response whose first tool choice was required."""

        def mark_message(message: AIMessage) -> AIMessage:
            response_metadata = dict(message.response_metadata)
            response_metadata[_INITIAL_REQUIRED_TOOL_METADATA_KEY] = (
                self._tool_name
            )
            return message.model_copy(update={
                "id": message.id or f"codecrow-required-tool-{uuid4()}",
                "response_metadata": response_metadata,
            })

        if isinstance(response, AIMessage):
            return mark_message(response)

        result = list(getattr(response, "result", ()) or ())
        for index in range(len(result) - 1, -1, -1):
            if not isinstance(result[index], AIMessage):
                continue
            result[index] = mark_message(result[index])
            return ModelResponse(
                result=result,
                structured_response=getattr(
                    response,
                    "structured_response",
                    None,
                ),
            )
        return response

    def wrap_model_call(
            self,
            request: ModelRequest,
            handler: Callable[[ModelRequest], Any],
    ) -> Any:
        prepared_request = self._prepare_request(request)
        response = handler(prepared_request)
        if prepared_request is request:
            return response
        return self._mark_narrowed_response(response)

    async def awrap_model_call(
            self,
            request: ModelRequest,
            handler: Callable[[ModelRequest], Awaitable[Any]],
    ) -> Any:
        prepared_request = self._prepare_request(request)
        response = await handler(prepared_request)
        if prepared_request is request:
            return response
        return self._mark_narrowed_response(response)

    @hook_config(can_jump_to=["model"])
    def after_model(self, state: Mapping[str, Any], runtime: Any) -> Any:
        """Retry a noncompliant turn before any other tool can run."""
        messages = state.get("messages") or ()
        latest_message = messages[-1] if messages else None
        response_metadata = getattr(
            latest_message,
            "response_metadata",
            None,
        )
        if (
            not isinstance(response_metadata, Mapping)
            or response_metadata.get(_INITIAL_REQUIRED_TOOL_METADATA_KEY)
            != self._tool_name
        ):
            return None

        tool_calls = tuple(
            getattr(latest_message, "tool_calls", None) or ()
        )
        tool_names = tuple(_tool_name(tool_call) for tool_call in tool_calls)
        if tool_names and all(
            tool_name == self._tool_name
            for tool_name in tool_names
        ):
            return None

        logger.warning(
            "MCP provider ignored required first tool; retrying before "
            "tool execution: required=%s returned=%s",
            self._tool_name,
            list(tool_names),
        )
        return {
            "messages": [RemoveMessage(id=latest_message.id)],
            "jump_to": "model",
        }


class ModelRequestSettingsMiddleware(AgentMiddleware):
    """Apply one request's provider settings to every recursive model turn."""

    def __init__(self, *, settings: Mapping[str, Any], usage_stage: str = "mcp_agent"):
        super().__init__()
        self._settings = dict(settings)
        self._usage_stage = usage_stage

    def _prepare_request(self, request: ModelRequest) -> ModelRequest:
        model_settings = dict(request.model_settings)
        for key, value in self._settings.items():
            if (
                isinstance(value, Mapping)
                and isinstance(model_settings.get(key), Mapping)
            ):
                merged_value = dict(model_settings[key])
                merged_value.update(value)
                model_settings[key] = merged_value
            else:
                model_settings[key] = value
        return request.override(model_settings=(
            _openrouter_model_settings(
                request.model,
                model_settings,
            )
        ))

    def wrap_model_call(
            self,
            request: ModelRequest,
            handler: Callable[[ModelRequest], Any],
    ) -> Any:
        return handler(self._prepare_request(request))

    async def awrap_model_call(
            self,
            request: ModelRequest,
            handler: Callable[[ModelRequest], Awaitable[Any]],
    ) -> Any:
        response = await invoke_review_model(self._usage_stage, handler, self._prepare_request(request))
        return response


class FinalResponseReserveMiddleware(AgentMiddleware):
    """Allow direct structured completion with bounded terminal recovery."""

    state_schema = FinalResponseReserveState

    def __init__(
            self,
            *,
            exploration_model_calls: int,
            structured_output: bool = False,
            terminal_effort: ReasoningEffort | None = None,
    ):
        super().__init__()
        self._exploration_model_calls = exploration_model_calls
        self._structured_output = structured_output
        self._terminal_effort = terminal_effort
        self._max_model_calls = agent_model_call_limit(
            exploration_model_calls,
            structured_output=structured_output,
        )

    @property
    def max_model_calls(self) -> int:
        return self._max_model_calls

    @staticmethod
    def _state_synthesis_start(state: Mapping[str, Any]) -> int | None:
        value = state.get("agent_final_response_start_call")
        return value if isinstance(value, int) and not isinstance(value, bool) else None

    def _prepare_request(self, request: ModelRequest) -> ModelRequest:
        completed_calls = request.state.get("run_model_call_count", 0)
        glimmer = (getattr(unwrap_llm_delegate(request.model), "model_name", None)
                   == "muse-glimmer-1.5-30b-nvfp4")
        if glimmer and any(isinstance(m, AIMessage) and m.invalid_tool_calls for m in request.messages):
            # Muse parses every historical argument as JSON, even when LangChain
            # already rejected the call. Keep the ID and error on the wire. Never
            # turn an invalid call into an executable one or edit graph state.
            rejected = {m.tool_call_id for m in request.messages
                        if isinstance(m, ToolMessage) and m.status == "error"}
            request = request.override(messages=[
                m.model_copy(update={"invalid_tool_calls": [
                    {**call, "args": "{}"} if call.get("id") in rejected else call
                    for call in m.invalid_tool_calls
                ]}) if isinstance(m, AIMessage) and m.invalid_tool_calls else m
                for m in request.messages
            ])
        synthesis_start = self._state_synthesis_start(request.state)
        response_format = request.response_format
        model_settings = _openrouter_model_settings(
            request.model,
            request.model_settings,
        )
        if os.environ.get("CODECROW_CODEX_BENCHMARK") == "1" and isinstance(response_format, ToolStrategy):
            schema_tool_name = _single_structured_output_tool_name(response_format)
            if schema_tool_name:
                model_settings = {**model_settings, "extra_body": {
                    **model_settings.get("extra_body", {}),
                    "codecrow_terminal_tools": [schema_tool_name],
                }}
        if (
            isinstance(response_format, ToolStrategy)
            and _supports_parallel_tool_control(request.model)
        ):
            # One schema tool call is one terminal response. Keep repository
            # tools available for exploration, but do not let a provider mix a
            # repository read with the response schema or emit competing schema
            # calls in the same model turn.
            model_settings["parallel_tool_calls"] = False

        in_synthesis = (
            synthesis_start is not None
            or completed_calls >= self._exploration_model_calls
        )
        if not in_synthesis:
            # Keep ToolStrategy available alongside repository tools so the
            # model's terminal reasoning turn can return the structured answer
            # directly. The reserved tools-disabled phase below is only a
            # ceiling/noncompliance fallback.
            if model_settings == request.model_settings:
                return request
            return request.override(model_settings=model_settings)

        if self._terminal_effort is not None:
            model_settings.update(reasoning_request_kwargs(request.model, self._terminal_effort, task="synthesis"))
        if synthesis_start is None:
            synthesis_start = self._exploration_model_calls
        synthesis_attempt = completed_calls - synthesis_start + 1
        record_compute_decision("agent_finalization", explorationCalls=completed_calls,
                                explorationLimit=self._exploration_model_calls,
                                finalizationAttempt=synthesis_attempt,
                                reason="exploration_budget_exhausted" if completed_calls >= self._exploration_model_calls else "early_finalization")

        logger.info(
            "MCP agent entering reserved final-response call: "
            "model_call=%s/%s synthesis_attempt=%s repository_tools_disabled=%s "
            "structured_output=%s exploration_calls=%s",
            completed_calls + 1,
            self._max_model_calls,
            synthesis_attempt,
            len(request.tools),
            request.response_format is not None,
            self._exploration_model_calls,
        )
        schema_tool_name = (
            _single_structured_output_tool_name(response_format)
            if isinstance(response_format, ToolStrategy)
            else None
        )
        schema = self._schema_model(response_format)
        # ToolStrategy replaces a named choice with "any" in LangChain. Bind the
        # sole final tool explicitly and validate its result in this middleware.
        final_tools = ([{
            "type": "function",
            "function": {
                "name": schema_tool_name,
                "description": schema.__doc__ or "Return the final structured response.",
                "parameters": schema.model_json_schema(),
            },
        }] if schema is not None and schema_tool_name else [])
        messages = request.messages
        # Glimmer's native tool parser can pick a read from the transcript
        # even when the only advertised tool is the named response schema.
        # Keep the reminder local to synthesis, after the last observation.
        if glimmer and final_tools and schema_tool_name == "FileReviewBatchOutput":
            messages = [*messages, HumanMessage(content=(
                "Submit the completed review now by calling FileReviewBatchOutput exactly once. "
                "Cover every requested file using the evidence already gathered. "
                "Repository tools are closed. Follow the advertised schema and any correction above."
            ))]
        return request.override(
            messages=messages,
            tools=final_tools,
            tool_choice=schema_tool_name,
            response_format=None if final_tools else response_format,
            model_settings=model_settings,
            system_message=self._append_final_response_instruction(
                request.system_message,
            ),
        )

    @staticmethod
    def _append_final_response_instruction(
            system_message: SystemMessage | None,
    ) -> SystemMessage:
        if system_message is None:
            return SystemMessage(content=_FINAL_RESPONSE_INSTRUCTION)

        separator = "\n\n"
        if isinstance(system_message.content, str):
            content: str | list[Any] = (
                f"{system_message.content}{separator}"
                f"{_FINAL_RESPONSE_INSTRUCTION}"
            )
        else:
            content = [
                *system_message.content,
                f"{separator}{_FINAL_RESPONSE_INSTRUCTION}",
            ]
        return system_message.model_copy(update={"content": content})

    @staticmethod
    def _json_payload(text: str) -> Any:
        """Load exact JSON, optionally inside one Markdown response fence."""
        stripped = text.strip()
        candidates = [stripped]
        if stripped.startswith("```"):
            lines = stripped.splitlines()
            if lines:
                lines = lines[1:]
            if lines and lines[-1].strip() == "```":
                lines = lines[:-1]
            candidates.append("\n".join(lines).strip())

        for candidate in candidates:
            if not candidate:
                continue
            try:
                return json.loads(candidate)
            except (TypeError, ValueError):
                continue
        raise ValueError("response content is not exact JSON")

    @staticmethod
    def _schema_model(response_format: Any) -> type[BaseModel] | None:
        if not isinstance(response_format, ToolStrategy):
            return None
        schema = getattr(response_format, "schema", None)
        if (
            isinstance(schema, type)
            and issubclass(schema, BaseModel)
        ):
            return schema
        return None

    @classmethod
    def _validate_structured_candidate(
            cls,
            schema: type[BaseModel],
            candidate: Any,
    ) -> BaseModel:
        if isinstance(candidate, str):
            candidate = cls._json_payload(candidate)
        try:
            return schema.model_validate(candidate)
        except (TypeError, ValueError):
            # Providers occasionally return the value of a schema's only list
            # property as the JSON root. There is only one unambiguous wrapper
            # in that case; Pydantic still validates the complete nested shape.
            if isinstance(candidate, list) and len(schema.model_fields) == 1:
                field_name, field = next(iter(schema.model_fields.items()))
                if cls._annotation_accepts_list(field.annotation):
                    return schema.model_validate({field_name: candidate})
            raise

    @classmethod
    def _annotation_accepts_list(cls, annotation: Any) -> bool:
        """Return whether a field explicitly accepts a JSON-array value."""
        origin = get_origin(annotation)
        if annotation is list or origin is list:
            return True
        if origin is Annotated:
            arguments = get_args(annotation)
            return bool(arguments) and cls._annotation_accepts_list(arguments[0])
        if origin in {Union, UnionType}:
            return any(
                argument is not type(None)
                and cls._annotation_accepts_list(argument)
                for argument in get_args(annotation)
            )
        return False

    @classmethod
    def _recover_structured_response(
            cls,
            response: Any,
            response_format: Any,
    ) -> tuple[BaseModel | None, AIMessage | None, str | None]:
        """Validate provider JSON from the same call without another model turn."""
        schema = cls._schema_model(response_format)
        if schema is None:
            return None, None, None

        invalid_message, validation_error = None, None
        response_messages = tuple(getattr(response, "result", ()) or ())
        for message in reversed(response_messages):
            if not isinstance(message, AIMessage):
                continue

            schema_tool_name = _single_structured_output_tool_name(
                response_format,
            )
            for tool_call in getattr(message, "tool_calls", ()) or ():
                if (
                    isinstance(tool_call, Mapping)
                    and tool_call.get("name") == schema_tool_name
                ):
                    try:
                        recovered = cls._validate_structured_candidate(
                            schema,
                            tool_call.get("args"),
                        )
                    except (TypeError, ValueError) as error:
                        invalid_message = message
                        validation_error = (
                            json.dumps(error.errors(include_input=False, include_url=False), default=str)
                            if hasattr(error, "errors") else str(error)
                        )
                        continue
                    return recovered, message, None

            content = extract_llm_response_text(message)
            if not content.strip():
                continue
            try:
                recovered = cls._validate_structured_candidate(schema, content)
            except (TypeError, ValueError):
                continue
            return recovered, message, None
        return None, invalid_message, validation_error

    @classmethod
    def _expose_structured_response(
            cls,
            response: Any,
            response_format: Any,
    ) -> Any:
        """Make LangChain's in-graph result visible to mcp-use as JSON."""
        structured_response = getattr(response, "structured_response", None)
        source_message: AIMessage | None = None
        if isinstance(structured_response, BaseModel):
            source_message = next((
                message
                for message in reversed(response.result)
                if isinstance(message, AIMessage)
            ), None)
        else:
            structured_response, source_message, validation_error = (
                cls._recover_structured_response(
                    response,
                    response_format,
                )
            )
            if validation_error is not None and source_message is not None:
                identified = source_message.model_copy(update={
                    "response_metadata": {
                        **source_message.response_metadata,
                        "codecrow_schema_validation_error": validation_error,
                    },
                })
                response = ModelResponse(
                    result=[identified if message is source_message else message
                            for message in response.result],
                    structured_response=None,
                )
            if structured_response is not None:
                logger.info(
                    "MCP agent recovered structured response locally from "
                    "provider JSON: schema=%s",
                    type(structured_response).__name__,
                )

        if not isinstance(structured_response, BaseModel):
            return response
        if source_message is None:
            return response

        # ToolStrategy represents the final value as a schema tool call.
        # mcp-use 1.7 ignores the parallel ``structured_response`` state and
        # otherwise reports that call as a normal tool event followed by
        # "No output generated". Replace only the middleware response view;
        # the already validated structured value remains graph state.
        visible_message = source_message.model_copy(update={
            "content": structured_response.model_dump_json(),
            "tool_calls": [],
            "invalid_tool_calls": [],
        })
        logger.info(
            "MCP agent completed in-graph structured response: schema=%s",
            type(structured_response).__name__,
        )
        return ModelResponse(
            result=[visible_message],
            structured_response=structured_response,
        )

    def wrap_model_call(
            self,
            request: ModelRequest,
            handler: Callable[[ModelRequest], Any],
    ) -> Any:
        prepared_request = self._prepare_request(request)
        response = handler(prepared_request)
        return self._expose_structured_response(
            response,
            request.response_format,
        )

    async def awrap_model_call(
            self,
            request: ModelRequest,
            handler: Callable[[ModelRequest], Awaitable[Any]],
    ) -> Any:
        prepared_request = self._prepare_request(request)
        response = await handler(prepared_request)
        return self._expose_structured_response(
            response,
            request.response_format,
        )

    @hook_config(can_jump_to=["model", "end"])
    def after_model(self, state: Mapping[str, Any], runtime: Any) -> Any:
        """Enter synthesis, correct once, then terminate the tool graph."""
        if not self._structured_output:
            return None
        if state.get("structured_response") is not None:
            return None

        completed_calls = state.get("run_model_call_count", 0)
        synthesis_start = self._state_synthesis_start(state)
        messages = state.get("messages") or ()
        latest_message = messages[-1] if messages else None
        latest_tool_calls = getattr(latest_message, "tool_calls", None)

        if synthesis_start is None and completed_calls > self._exploration_model_calls:
            synthesis_start = self._exploration_model_calls

        if synthesis_start is None:
            if completed_calls < self._exploration_model_calls:
                if latest_tool_calls:
                    return None
                if latest_message is not None and extract_llm_response_text(latest_message).strip():
                    record_compute_decision("agent_exploration_continuation", completedCalls=completed_calls)
                    logger.info("Continuing the same MCP exploration after a prose-only turn: model_call=%d/%d",
                                completed_calls, self._max_model_calls)
                    return {
                        "messages": [{"role": "user", "content": "Continue this review. Execute the next repository lookup you need as a tool call, or return the structured review now if the evidence is sufficient."}],
                        "jump_to": "model",
                    }

            # Keep the phase transition in graph state rather than mutable
            # middleware fields. Each prompt agent can therefore finish early,
            # run concurrently, or execute a final parallel tool-read turn
            # without sharing synthesis accounting with another request.
            transition: dict[str, Any] = {
                "agent_final_response_start_call": completed_calls,
            }
            if latest_tool_calls:
                # Execute the last legitimate exploration tool calls first. The
                # normal tool route returns to a model request, where the marker
                # above disables repository tools and exposes the schema.
                return transition

            logger.info(
                "MCP agent returned free-form output instead of the required "
                "schema; entering forced final-response recovery call %s/%s",
                completed_calls + 1,
                self._max_model_calls,
            )
            transition["jump_to"] = "model"
            return transition

        synthesis_calls_completed = completed_calls - synthesis_start
        if synthesis_calls_completed == 1:
            # ModelCallLimitMiddleware runs first on the reverse after-model
            # chain, so this count includes the first failed synthesis call.
            # Jump exactly once; final schema parsing is local and never starts
            # an unbounded ToolStrategy retry loop.
            logger.warning(
                "MCP agent schema synthesis returned no structured response; "
                "using separate correction call %s/%s",
                completed_calls + 1,
                self._max_model_calls,
            )
            retry: dict[str, Any] = {"jump_to": "model"}
            if latest_tool_calls:
                # A declined tool call still needs a result before the correction turn.
                validation_error = (getattr(latest_message, "response_metadata", {}) or {}).get(
                    "codecrow_schema_validation_error"
                )
                correction = (
                    "The final response failed schema validation: " + validation_error
                    + ". Correct only the invalid structure or fields. Preserve the review "
                    "findings and source evidence already supplied. Return the required "
                    "schema tool with native JSON arrays and objects, not JSON-encoded strings."
                    if validation_error else
                    "Repository exploration is complete. This tool call was not "
                    "executed. Return the required structured final response "
                    "using the available evidence."
                )
                retry["messages"] = [
                    ToolMessage(
                        content=correction,
                        tool_call_id=call["id"], name=call["name"], status="error",
                    )
                    for call in latest_tool_calls
                ]
            return retry

        if synthesis_calls_completed >= 2:
            # A provider may ignore the final schema tool and repeat a repository
            # tool name from the transcript. LangChain's ToolNode inventory is
            # static, so request-time tools=[] alone does not prevent that stale
            # call from executing and routing to an implicit third synthesis
            # call. End the terminal phase explicitly; the shared execution
            # boundary will reject any non-schema value and its caller can use
            # the established direct recovery path without a misleading 6/6
            # model-limit failure or another repository read.
            logger.warning(
                "MCP agent schema correction returned no structured response; "
                "ending terminal phase after %s synthesis calls",
                synthesis_calls_completed,
            )
            return {"jump_to": "end"}

        return None


class RecursiveMCPAgent(MCPAgent):
    """Apply shared call and recursion behavior to the internal agent graph."""

    def __init__(
            self,
            *args: Any,
            recursion_limit: int = 50,
            output_schema: type[BaseModel] | None = None,
            preloaded_tools: Sequence[BaseTool] | None = None,
            initial_required_tool_name: str | None = None,
            model_request_settings: Mapping[str, Any] | None = None,
            usage_stage: str = "mcp_agent",
            **kwargs: Any,
    ):
        self._custom_recursion_limit = recursion_limit
        self._output_schema = output_schema
        self._initial_required_tool_name = initial_required_tool_name
        self._model_request_settings = dict(model_request_settings or {})
        self._usage_stage = usage_stage
        self._preloaded_tools = (
            None
            if preloaded_tools is None
            else tuple(preloaded_tools)
        )
        super().__init__(*args, **kwargs)

    async def initialize(self) -> None:
        """Build a request graph from the shared service's cached tool set."""
        if self._preloaded_tools is None:
            await super().initialize()
            return

        self._tools = list(self._preloaded_tools)
        await self._create_system_message_from_tools(self._tools)
        self._agent_executor = self._create_agent()
        self._initialized = True
        logger.info(
            "RecursiveMCPAgent initialized from %d preloaded tool(s)",
            len(self._tools),
        )

    def _create_agent(self):
        """Build the pinned mcp-use graph with a final-response reserve."""
        logger.debug("Creating MCP agent with %s tools", len(self._tools))
        system_prompt: SystemMessage | str = (
            self._system_message or "You are a helpful assistant"
        )
        tool_names = [tool.name for tool in self._tools]
        logger.info("MCP agent ready with tools: %s", ", ".join(tool_names))

        middleware: list[Any] = []
        if self.retry_on_error:
            middleware.append(tool_error_handler)
        model_request_settings = getattr(
            self,
            "_model_request_settings",
            {},
        )
        # OpenRouter's endpoint capability requirement belongs to every agent
        # turn, including an exact required first tool. Keep this middleware in
        # the graph even when the caller has no additional model settings.
        middleware.append(ModelRequestSettingsMiddleware(
            settings=model_request_settings,
            usage_stage=getattr(self, "_usage_stage", "mcp_agent"),
        ))
        structured_output = self._output_schema is not None
        final_response_middleware = FinalResponseReserveMiddleware(
            exploration_model_calls=self.max_steps,
            structured_output=structured_output,
            terminal_effort=ReasoningEffort.LOW if getattr(self, "_usage_stage", "") == "stage_1" else None,
        )
        middleware.append(final_response_middleware)
        if self._initial_required_tool_name:
            # FinalResponseReserveMiddleware stays outside this middleware. If a
            # caller configures too few calls to explore, its tool removal wins;
            # normal exploration forces the first tool without changing the
            # inventory used by later automatic-choice turns.
            middleware.append(InitialRequiredToolMiddleware(
                tool_name=self._initial_required_tool_name,
            ))
        if "ChatMuseGlimmer" in llm_class_names(self.llm):
            middleware.append(MuseToolMiddleware())
        middleware.append(EvidenceAcquisitionMiddleware())
        middleware.append(ModelCallLimitMiddleware(
            run_limit=final_response_middleware.max_model_calls,
            exit_behavior="error",
        ))

        llm_model = self.llm
        assert isinstance(llm_model, BaseChatModel), (
            "LLM must be a BaseChatModel instance"
        )
        agent = create_agent(
            model=llm_model,
            tools=self._tools,
            system_prompt=system_prompt,
            middleware=middleware,
            response_format=(
                ToolStrategy(schema=self._output_schema)
                if self._output_schema is not None
                else None
            ),
            debug=self.verbose,
        ).with_config({"recursion_limit": self.recursion_limit})
        logger.debug(
            "Created MCP agent with max_steps=%s and %s callbacks",
            self.max_steps,
            len(self.callbacks),
        )
        return agent

    async def _attempt_structured_output(
            self,
            raw_result: str,
            *args: Any,
            **kwargs: Any,
    ):
        # mcp-use treats LangChain's artificial model-call-limit message as a
        # normal final AI message and otherwise sends it through another model
        # call for schema conversion. Reject it before it can become fabricated
        # structured output.
        reject_mcp_use_model_call_limit_output(raw_result)
        response = await invoke_review_model(getattr(self, "_usage_stage", "mcp_agent") + "_structured_recovery", super()._attempt_structured_output,
            raw_result,
            *args,
            **kwargs,
        )
        return response

    @staticmethod
    def _validated_stream_output(
            output: Any,
            schema: type[BaseModel],
    ) -> BaseModel:
        """Return one typed terminal value or reject the adapter's sentinel."""
        if isinstance(output, schema):
            return output

        candidate: Any = output
        if not isinstance(candidate, (str, Mapping, list)):
            candidate = extract_llm_response_text(candidate)
        try:
            return FinalResponseReserveMiddleware._validate_structured_candidate(
                schema,
                candidate,
            )
        except (TypeError, ValueError, AttributeError) as exception:
            raise ValueError(
                "MCP agent terminal response did not satisfy the required "
                f"{schema.__name__} schema"
            ) from exception

    async def stream(self, *args: Any, **kwargs: Any):
        if self._agent_executor is None:
            await self.initialize()

        executor = self._agent_executor
        if executor and not getattr(executor, "_is_patched_recursion", False):
            original_astream = executor.astream
            limit = self._custom_recursion_limit

            async def patched_astream(
                    input_data: Any,
                    config: dict[str, Any] | None = None,
                    **astream_kwargs: Any,
            ):
                graph_config = dict(config or {})
                graph_config["recursion_limit"] = limit
                async for chunk in original_astream(
                    input_data,
                    config=graph_config,
                    **astream_kwargs,
                ):
                    yield chunk

            executor.astream = patched_astream
            executor._is_patched_recursion = True
            logger.info(
                "RecursiveMCPAgent: patched recursion limit to %s",
                limit,
            )

        async for item in super().stream(*args, **kwargs):
            reject_mcp_use_model_call_limit_output(item)
            if self._output_schema is not None and not (
                isinstance(item, tuple) and len(item) == 2
            ):
                item = self._validated_stream_output(
                    item,
                    self._output_schema,
                )
            yield item
