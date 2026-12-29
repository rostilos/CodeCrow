"""Real LangChain/provider serialization regression; HTTP stays in MockTransport."""
import asyncio
import json
from types import SimpleNamespace
from pydantic import BaseModel
import httpx
from unittest.mock import patch
from langchain.agents import create_agent
from langchain.agents.middleware import ModelCallLimitMiddleware
from langchain.agents.structured_output import ToolStrategy
from langchain_core.messages import HumanMessage, ToolMessage
from langchain_core.tools import tool
from langchain_openai import ChatOpenAI
from llm.llm_factory import ChatOpenRouter, ChatRunware, LLMFactory
from model.multi_stage import FileReviewBatchOutput
from service.agent.recursive_mcp_agent import FinalResponseReserveMiddleware

@tool
def getReviewFileContent(filePath: str) -> str:
    """Read repository source."""
    raise AssertionError('Repository tools must not execute during finalization')

async def exercise(model_type, correction, base_url=None, streaming=False, model_id='deepseek:v4@flash'):
    requests = []
    async def respond(request):
        body = json.loads(request.content)
        requests.append(body)
        if base_url:
            assert str(request.url) == f'{base_url}/chat/completions'
            assert request.headers['authorization'] == 'Bearer offline-test-key'
            assert body['model'] == model_id
            assert body['max_completion_tokens'] == 512
            assert 'temperature' not in body
            assert body['top_p'] == 0.95
        if model_type is ChatOpenRouter:
            assert 'parallel_tool_calls' not in body
            assert body['provider'] == {'only': ['cloudflare', 'relace'], 'require_parameters': True}
        assert body['tool_choice'] == {'type': 'function', 'function': {'name': 'FileReviewBatchOutput'}}, body['tool_choice']
        assert [t['function']['name'] for t in body['tools']] == ['FileReviewBatchOutput']
        assert 'reviews' in body['tools'][0]['function']['parameters']['properties']
        name = 'FileReviewBatchOutput'
        args = {'reviews': json.dumps([{'file': 'a.py', 'analysis_summary': 'checked', 'issues': []}])}
        if correction == 'repository' and len(requests) == 1:
            name, args = 'getReviewFileContent', {'filePath': 'a.py'}
        if correction == 'schema' and len(requests) == 1:
            args = {'reviews': [{'file': 'a.py', 'issues': []}]}
        if len(requests) == 2:
            assert body['messages'][-1]['role'] == 'tool'
            assert body['messages'][-1]['tool_call_id'] == 'call-1'
            if base_url:
                assert body['messages'][-2]['reasoning_content'] == 'continue the tool turn'
            if correction == 'schema':
                feedback = body['messages'][-1]['content']
                assert 'schema validation' in feedback
                assert 'analysis_summary' in feedback
                assert 'Preserve the review findings' in feedback
                assert 'was not executed' not in feedback
        tool_call = {'id': f'call-{len(requests)}', 'type': 'function',
                     'function': {'name': name, 'arguments': json.dumps(args)}}
        message = {'role': 'assistant', 'content': None, 'tool_calls': [tool_call]}
        if base_url:
            message['reasoning_content'] = 'continue the tool turn'
        if streaming:
            assert body['stream'] is True
            assert body['stream_options'] == {'include_usage': True}
            tool_call['index'] = 0
            chunk = {'id': 'offline', 'object': 'chat.completion.chunk', 'created': 0, 'model': 'offline',
                     'choices': [{'index': 0, 'finish_reason': 'tool_calls', 'delta': message}]}
            usage = {**chunk, 'choices': [], 'usage': {
                'prompt_tokens': 2, 'completion_tokens': 1, 'total_tokens': 3, 'cost': 0.0001}}
            return httpx.Response(200, headers={'Content-Type': 'text/event-stream'},
                                  text=f'data: {json.dumps(chunk)}\n\ndata: {json.dumps(usage)}\n\ndata: [DONE]\n\n')
        return httpx.Response(200, json={'id': 'offline', 'object': 'chat.completion', 'model': 'offline',
            'choices': [{'index': 0, 'finish_reason': 'tool_calls', 'message': message}],
            'usage': {'prompt_tokens': 0, 'completion_tokens': 0, 'total_tokens': 0}})
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
        options = {'extra_body': {'provider': {'only': ['cloudflare', 'relace'], 'require_parameters': True}}} if model_type is ChatOpenRouter else {}
        if base_url:
            with patch('llm.ssrf_safe_transport.create_ssrf_safe_http_client', return_value=None), \
                 patch('llm.ssrf_safe_transport.create_ssrf_safe_async_http_client', return_value=http):
                model = LLMFactory.create_llm(
                    model_id, 'OPENAI_COMPATIBLE', 'offline-test-key',
                    ai_base_url=base_url, max_tokens=512, temperature=0.0,
                    ai_custom_parameters={'extra_body': {'temperature': 0.5, 'top_p': 0.95}},
                )
            assert isinstance(model, model_type)
            model.streaming = streaming
        else:
            model = model_type(api_key='offline-test-key', model='offline', http_async_client=http, max_retries=0, **options)
        reserve = FinalResponseReserveMiddleware(exploration_model_calls=0, structured_output=True)
        graph = create_agent(model, tools=[getReviewFileContent], response_format=ToolStrategy(FileReviewBatchOutput), middleware=[reserve, ModelCallLimitMiddleware(run_limit=2, exit_behavior='error')])
        result = await graph.ainvoke({'messages': [('user', 'Review a.py')]})
        assert result['structured_response'].reviews[0].file == 'a.py'
        assert len(requests) == (2 if correction else 1)
        if streaming:
            messages = [message for message in result['messages'] if message.type == 'ai']
            assert len(messages) == 2
            assert all(message.response_metadata['token_usage']['cost'] == 0.0001 for message in messages)

async def exercise_saved_context_description():
    from service.command.command_service import CommandService
    async def respond(request):
        payload = json.loads(request.content)
        assert payload['response_format']['type'] == 'json_schema'
        return httpx.Response(200, json={
            'id': 'offline-description', 'object': 'chat.completion', 'model': 'offline',
            'choices': [{'index': 0, 'finish_reason': 'stop', 'message': {
                'role': 'assistant', 'content': json.dumps({
                    'summary': 'Description from saved PR context', 'diagram': '', 'diagramType': 'ASCII'})}}],
            'usage': {'prompt_tokens': 10, 'completion_tokens': 10, 'total_tokens': 20}})
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
        model = ChatOpenAI(api_key='offline-test-key', model='offline', http_async_client=http, max_retries=0)
        result = await CommandService()._execute_summarize(model, None, 'Saved PR context', False, None)
        assert result['summary'] == 'Description from saved PR context'


async def exercise_openrouter_exploration():
    requests, tool_reads = [], []
    routing = {'only': ['cloudflare', 'relace'], 'order': ['cloudflare', 'relace'], 'require_parameters': True}
    @tool
    def read_source(path: str) -> str:
        """Read a source file."""
        tool_reads.append(path)
        return 'def example(): return 1'
    def respond(request):
        body = json.loads(request.content)
        requests.append(body)
        assert 'parallel_tool_calls' not in body
        assert body['provider'] == routing
        assert {t['function']['name'] for t in body['tools']} == {'read_source', 'FileReviewBatchOutput'}
        if len(requests) == 1:
            return httpx.Response(200, json={'id': 'offline-plan', 'object': 'chat.completion', 'model': 'offline',
                'choices': [{'index': 0, 'finish_reason': 'stop', 'message': {
                    'role': 'assistant', 'content': 'Let me look at the implementation.'}}]})
        if len(requests) == 2:
            assert any(m.get('content') == 'Let me look at the implementation.' for m in body['messages'])
            name, args = 'read_source', {'path': 'a.py'}
        else:
            assert body['messages'][-1]['role'] == 'tool'
            assert body['messages'][-1]['content'] == 'def example(): return 1'
            name, args = 'FileReviewBatchOutput', {'reviews': [{'file': 'a.py', 'analysis_summary': 'checked', 'issues': []}]}
        return httpx.Response(200, json={'id': 'offline-exploration', 'object': 'chat.completion', 'model': 'offline',
            'choices': [{'index': 0, 'finish_reason': 'tool_calls', 'message': {'role': 'assistant', 'content': None,
                'tool_calls': [{'id': f'call-{len(requests)}', 'type': 'function', 'function': {'name': name, 'arguments': json.dumps(args)}}]}}],
            'usage': {'prompt_tokens': 0, 'completion_tokens': 0, 'total_tokens': 0}})
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
        model = ChatOpenRouter(api_key='offline-test-key', model='offline', http_async_client=http, max_retries=0,
                               extra_body={'provider': routing})
        graph = create_agent(model, tools=[read_source], response_format=ToolStrategy(FileReviewBatchOutput),
            middleware=[FinalResponseReserveMiddleware(exploration_model_calls=4, structured_output=True),
                        ModelCallLimitMiddleware(run_limit=6, exit_behavior="error")])
        result = await graph.ainvoke({'messages': [('user', 'Review a.py')]})
        assert result['structured_response'].reviews[0].file == 'a.py'
        assert len(requests) == 3 and tool_reads == ['a.py']


async def exercise_compatible_recovery():
    from service.review.orchestrator.stage_1_file_review import _invoke_stage_1_batch_llm
    from service.review.orchestrator.stage_2_cross_file import _invoke_stage_2_llm
    requests = []
    answer = {'reviews': [{'file': 'a.py', 'analysis_summary': 'checked', 'issues': [], 'confidence': 'HIGH'}]}
    def respond(request):
        payload = json.loads(request.content)
        requests.append(payload)
        return httpx.Response(200, json={
            'id': 'offline-recovery', 'object': 'chat.completion', 'model': 'offline',
            'choices': [{'index': 0, 'finish_reason': 'stop', 'message': {'role': 'assistant', 'content': json.dumps(answer)}}],
            'usage': {'prompt_tokens': 10, 'completion_tokens': 10, 'total_tokens': 20}})
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
        with httpx.Client(transport=httpx.MockTransport(respond)) as sync:
            with patch('llm.ssrf_safe_transport.create_ssrf_safe_http_client', return_value=sync), \
                 patch('llm.ssrf_safe_transport.create_ssrf_safe_async_http_client', return_value=http):
                model = LLMFactory.create_llm('deepseek/deepseek-v4.1-flash-1017', 'OPENAI_COMPATIBLE', 'offline-test-key',
                    ai_base_url='https://openrouter.ai/api/v1', ai_custom_parameters={
                        'reasoning_effort': 'high', 'extra_body': {'reasoning': {'effort': 'high'}, 'provider': {'only': ['cloudflare']}}})
            assert isinstance(model, ChatOpenRouter)
            for configured, expected in [(None, 131_072), (4096, 4096), (262_144, 262_144)]:
                model.max_tokens = configured
                for stage in (1, 2):
                    answer = ({'reviews': [{'file': 'a.py', 'analysis_summary': 'checked', 'issues': [], 'confidence': 'HIGH'}]}
                              if stage == 1 else {'pr_risk_level': 'LOW', 'cross_file_issues': [], 'pr_recommendation': 'PASS', 'confidence': 'HIGH'})
                    for raw in (False, True):
                        if stage == 1:
                            result = await _invoke_stage_1_batch_llm(model, 'Review a.py', ['a.py'], force_unstructured=raw)
                            assert result == []
                        else:
                            result = await _invoke_stage_2_llm(model, 'Review a.py', 'budget-check', force_unstructured=raw)
                            assert result is not None and result.cross_file_issues == []
                        effort = 'none' if stage == 1 or raw else 'high'
                        body = requests[-1]
                        assert body['max_tokens'] == expected and 'max_completion_tokens' not in body
                        assert body['reasoning_effort'] == effort and body['reasoning'] == {'effort': effort}
                        assert body['provider'] == {'only': ['cloudflare']}
            assert len(requests) == 12
            assert model.reasoning_effort == 'high' and model.extra_body['reasoning']['effort'] == 'high'

async def exercise_native_openai_review():
    from llm.llm_factory import _provider_transport_settings
    from service.review.orchestrator.stage_1_file_review import _invoke_stage_1_batch_llm
    from service.review.orchestrator.stage_2_cross_file import _invoke_stage_2_llm
    from openai import APITimeoutError

    requests = []
    def respond(request):
        body = json.loads(request.content)
        requests.append((request.url.path, body))
        if 'temperature' in body:
            return httpx.Response(400, json={'error': {'message': 'Unsupported parameter: temperature'}})
        if request.url.path == '/v1/responses':
            return httpx.Response(200, json={
                'id': 'resp_test', 'object': 'response', 'created_at': 0, 'model': body['model'],
                'status': 'completed', 'output': [{'type': 'message', 'id': 'msg_test', 'role': 'assistant',
                    'status': 'completed', 'content': [{'type': 'output_text', 'text': 'ok', 'annotations': []}]}]})
        if len(requests) > 5:
            raise httpx.ReadTimeout('Lost result', request=request)
        return httpx.Response(200, json={'id': 'review', 'object': 'chat.completion', 'model': body['model'],
            'choices': [{'index': 0, 'finish_reason': 'stop', 'message': {'role': 'assistant', 'content': json.dumps(answer)}}]})

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
        settings = {**_provider_transport_settings(), 'http_async_client': http}
        with patch('llm.llm_factory._provider_transport_settings', return_value=settings):
            for name in ('gpt-6.2-sol', 'gpt-6.1-terra', 'gpt-6-luna', 'gpt-5.6-luna'):
                direct = LLMFactory.create_llm(name, 'OPENAI', 'offline-key')
                payload = direct.bind_tools([getReviewFileContent]).kwargs
                request = direct._get_request_payload('review', max_tokens=131_072, **payload)
                assert 'temperature' not in request and direct.max_retries == 0
                if name.startswith('gpt-6'):
                    assert request['max_output_tokens'] == 128_000 and 'input' in request
                else:
                    assert request['max_completion_tokens'] == 128_000
            native = LLMFactory.create_llm('unlisted-model', 'OPENAI', 'offline-key', temperature=0.3)
            assert 'temperature' not in native._get_request_payload('review')
            native.profile = {'temperature': True, 'reasoning_output': False}
            assert native._get_request_payload('review')['temperature'] == 0.3
            native.profile = {'temperature': True, 'reasoning_output': True, 'reasoning_effort_default': 'medium'}
            assert 'temperature' not in native._get_request_payload('review')
            assert native._get_request_payload('review', reasoning_effort='none')['temperature'] == 0.3
            assert native._get_request_payload('review', reasoning={'effort': 'none'})['temperature'] == 0.3
            extra = {'reasoning': {'effort': 'high'}, 'temperature': 0.6, 'store': False}
            payload = native._get_request_payload('review', reasoning_effort='none', extra_body=extra)
            assert 'temperature' not in payload and 'temperature' not in payload['extra_body']
            assert payload['extra_body']['store'] is False and extra['temperature'] == 0.6
            native.profile = {'temperature': False}
            assert 'temperature' not in native._get_request_payload('review', reasoning_effort='none')
            for name, provider in [('gpt-4o', 'OPENAI'), ('openai/o3', 'OPENROUTER')]:
                sampling = LLMFactory.create_llm(name, provider, 'offline-key', temperature=0.3)
                assert sampling._get_request_payload('review')['temperature'] == 0.3
            model = LLMFactory.create_llm('gpt-6.3-astra', 'OPENAI', 'offline-key', temperature=0.6, max_tokens=512)
        assert model.max_retries == 0
        await model.bind_tools([getReviewFileContent]).ainvoke('Review a.py')
        answer = {'reviews': [{'file': 'a.py', 'analysis_summary': 'checked', 'issues': [], 'confidence': 'HIGH'}]}
        for raw in (False, True):
            assert await _invoke_stage_1_batch_llm(model, 'Review a.py', ['a.py'], force_unstructured=raw) == []
        answer = {'pr_risk_level': 'LOW', 'cross_file_issues': [], 'pr_recommendation': 'PASS', 'confidence': 'HIGH'}
        for raw in (False, True):
            result = await _invoke_stage_2_llm(model, 'Review a.py', 'offline', force_unstructured=raw)
            assert result is not None and result.cross_file_issues == []
        try:
            await model.ainvoke('Lost result', temperature=0, extra_body={'temperature': 1})
        except APITimeoutError:
            pass
        else:
            raise AssertionError('Lost result must surface failure')
    assert [path for path, _ in requests] == ['/v1/responses'] + ['/v1/chat/completions'] * 5
    assert requests[0][1]['tools'] and requests[0][1]['max_output_tokens'] == 512
    assert ['response_format' in body for _, body in requests[1:5]] == [True, False, True, False]
    assert all('temperature' not in body for _, body in requests)
    assert all(body['max_completion_tokens'] == 512 for _, body in requests[1:])


async def exercise_native_stage_two_limits():
    from llm.llm_factory import _provider_transport_settings
    from model.dtos import ReviewRequestDto
    from model.multi_stage import ReviewPlan
    from service.review.execution_scheduler import FairReviewScheduler, review_execution
    from service.review.inference_usage import current_inference_usage
    from service.review.orchestrator.stage_2_cross_file import execute_stage_2_cross_file

    request = ReviewRequestDto(projectId=1, projectVcsWorkspace='workspace', projectVcsRepoSlug='repo',
        projectWorkspace='workspace', projectNamespace='project', aiProvider='OPENAI', aiModel='unlisted',
        aiApiKey='offline-key', changedFiles=['header.css'], currentCommitHash='a' * 40)
    plan = ReviewPlan(analysis_summary='style change', file_groups=[])
    answer = {'pr_risk_level': 'LOW', 'cross_file_issues': [], 'pr_recommendation': 'PASS', 'confidence': 'HIGH'}
    calls = []
    def respond(http_request):
        body = json.loads(http_request.content)
        calls.append((body['max_completion_tokens'], 'response_format' in body))
        if body['max_completion_tokens'] > limit:
            return httpx.Response(400, json={'error': {'message': 'Output cap too large',
                'code': 'invalid_value', 'param': 'max_completion_tokens'}})
        if recover and 'response_format' in body:
            return httpx.Response(400, json={'error': {'message': 'Schema rejected',
                'code': 'invalid_json_schema', 'param': 'response_format'}})
        return httpx.Response(200, json={'id': 'review', 'object': 'chat.completion', 'model': body['model'],
            'choices': [{'index': 0, 'finish_reason': 'stop', 'message': {'role': 'assistant', 'content': json.dumps(answer)}}]})

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
        settings = {**_provider_transport_settings(), 'http_async_client': http}
        with patch('llm.llm_factory._provider_transport_settings', return_value=settings):
            model = LLMFactory.create_llm(request.aiModel, request.aiProvider, request.aiApiKey)
        for profile, limit, recover in [(None, 128_000, False), ({'max_output_tokens': 32768}, 32768, True)]:
            model.profile = profile
            calls.clear()
            with review_execution(FairReviewScheduler(1), asyncio.Semaphore(1)):
                result = await execute_stage_2_cross_file(model, request, [], plan)
                assert result.cross_file_issues == []
                decision = next(d for d in current_inference_usage()['decisions'] if d['kind'] == 'stage_2_result')
                assert decision['completed'] == 1 and decision['failed'] == 0
            assert calls == ([(limit, True), (limit, False)] if recover else [(limit, True)])
            assert model._get_request_payload('review', reasoning={'effort': 'low'},
                max_tokens=131_072)['max_output_tokens'] == limit
            assert model._get_request_payload('review', max_tokens=4096)['max_completion_tokens'] == 4096


async def exercise_lost_provider_response():
    from openai import APITimeoutError
    for base_url in ('https://openrouter.ai/api/v1', 'https://api.openai.com/v1', 'https://api.runware.ai/v1'):
        requests = []
        def lost_response(request):
            requests.append(request)
            if base_url == 'https://api.runware.ai/v1':
                assert 'temperature' not in json.loads(request.content)
            raise httpx.ReadTimeout('Response lost after accepting request', request=request)
        async with httpx.AsyncClient(transport=httpx.MockTransport(lost_response)) as http:
            with httpx.Client(transport=httpx.MockTransport(lost_response)) as sync:
                with patch('llm.ssrf_safe_transport.create_ssrf_safe_http_client', return_value=sync), \
                     patch('llm.ssrf_safe_transport.create_ssrf_safe_async_http_client', return_value=http):
                    model = LLMFactory.create_llm('offline', 'OPENAI_COMPATIBLE', 'offline-test-key',
                        ai_base_url=base_url, ai_custom_parameters={'max_retries': 5})
                assert model.max_retries == 0
                try:
                    await model.ainvoke('offline response-loss test', temperature=0.25)
                except APITimeoutError as error:
                    from llm.provider_errors import raise_if_outcome_unknown
                    try:
                        raise_if_outcome_unknown(error)
                    except APITimeoutError as propagated:
                        assert propagated is error
                    else:
                        raise AssertionError('SDK timeout must not be eligible for a semantic fallback')
                else:
                    raise AssertionError('Lost provider response must fail')
                assert len(requests) == 1, 'A lost response must not repeat paid inference'

async def exercise_native_openrouter_routing():
    from openai import APITimeoutError, InternalServerError
    for order in (["azure"], ["azure", "openai"]):
        for failure in ("timeout", "server_error"):
            requests = []
            def respond(request):
                requests.append(json.loads(request.content))
                if failure == "timeout":
                    raise httpx.ReadTimeout("Outcome unknown", request=request)
                return httpx.Response(503, json={"error": {"message": "Unavailable"}})
            routing = {"order": order, "allow_fallbacks": False}
            with httpx.Client(transport=httpx.MockTransport(respond)) as http:
                with patch("llm.llm_factory.ChatOpenRouter", side_effect=lambda **kw: ChatOpenRouter(http_client=http, **kw)):
                    model = LLMFactory.create_llm("openai/gpt-4o", "OPENROUTER", "offline-key",
                        ai_custom_parameters={"extra_body": {"provider": routing}})
                try:
                    model.invoke("offline test")
                except (APITimeoutError, InternalServerError):
                    pass
                else:
                    raise AssertionError("Failed provider must surface failure")
            assert len(requests) == 1, "Provider routing must not add paid retries"
            assert requests[0]["provider"] == routing

async def exercise_runware_responses():
    from openai import APITimeoutError

    requests = []
    answer = {'reviews': [{'file': 'a.py', 'analysis_summary': 'checked', 'issues': []}]}
    async def respond(request):
        body = json.loads(request.content)
        requests.append(body)
        assert str(request.url) == 'https://api.runware.ai/v1/responses'
        assert request.headers['authorization'] == 'Bearer offline-test-key'
        assert body['model'] == 'operator-selected-model'
        assert body['max_output_tokens'] == 512 and body['store'] is False
        assert body['include'] == ['reasoning.encrypted_content']
        assert body['reasoning'] == {'effort': 'high'}
        assert not {'temperature', 'messages', 'reasoning_effort', 'previous_response_id'}.intersection(body)
        output = [{
            'type': 'message', 'id': 'msg_review', 'role': 'assistant', 'status': 'completed',
            'content': [{'type': 'output_text', 'text': json.dumps(answer), 'annotations': []}],
        }]
        if len(requests) == 1:
            assert body['tools'][0]['name'] == 'getReviewFileContent'
            assert 'function' not in body['tools'][0]
            output = [
                {'type': 'reasoning', 'id': 'rs_test', 'summary': [], 'encrypted_content': 'opaque-reasoning'},
                {'type': 'function_call', 'id': 'fc_test', 'call_id': 'call_test',
                 'name': 'getReviewFileContent', 'arguments': '{"filePath":"a.py"}', 'status': 'completed'},
            ]
        elif len(requests) == 2:
            reasoning, call, result = body['input'][1:]
            assert reasoning['encrypted_content'] == 'opaque-reasoning'
            assert call['type'] == 'function_call' and call['call_id'] == 'call_test'
            assert result == {'type': 'function_call_output', 'call_id': 'call_test', 'output': 'source'}
        elif len(requests) == 3:
            assert body['text']['format']['type'] == 'json_schema'
        else:
            raise httpx.ReadTimeout('Response lost after accepting request', request=request)
        return httpx.Response(200, json={
            'id': f'resp_test_{len(requests)}', 'object': 'response', 'created_at': 0,
            'model': body['model'], 'status': 'completed', 'output': output,
        })
    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
        with patch('llm.ssrf_safe_transport.create_ssrf_safe_http_client', return_value=None), \
             patch('llm.ssrf_safe_transport.create_ssrf_safe_async_http_client', return_value=http):
            model = LLMFactory.create_llm(
                'operator-selected-model', 'OPENAI_COMPATIBLE', 'offline-test-key',
                ai_base_url='https://api.runware.ai/v1/responses/', max_tokens=512,
                ai_custom_parameters={'use_responses_api': False, 'extra_body': {'reasoning_effort': 'high'}},
            )
            compatible = LLMFactory.create_llm(
                'operator-selected-model', 'OPENAI_COMPATIBLE', 'offline-test-key',
                ai_base_url='https://api.runware.ai/v1',
                ai_custom_parameters={'use_responses_api': True, 'store': False},
            )
            assert compatible.use_responses_api is True and compatible.store is False
            gemini = LLMFactory.create_llm(
                'google:gemini@3.8-flash', 'OPENAI_COMPATIBLE', 'offline-test-key',
                ai_base_url='https://api.runware.ai/v1',
            )
            for requested, expected in [(131_072, 65_536), (4096, 4096)]:
                payload = gemini._get_request_payload('review', max_tokens=requested)
                assert payload['max_completion_tokens'] == expected and 'temperature' not in payload
            assert gemini.max_retries == 0
        tools = model.bind_tools([getReviewFileContent])
        prompt = HumanMessage(content='Review a.py')
        call = await tools.ainvoke([prompt])
        assert call.tool_calls[0]['id'] == 'call_test'
        await tools.ainvoke([prompt, call, ToolMessage(content='source', tool_call_id='call_test')])
        review = await model.with_structured_output(FileReviewBatchOutput).ainvoke([prompt])
        assert review.reviews[0].file == 'a.py'
        try:
            await model.ainvoke([prompt])
        except APITimeoutError:
            pass
        else:
            raise AssertionError('Lost Responses API request must surface failure')
    assert len(requests) == 4, 'A lost Responses API reply must not repeat paid inference'


class MuseAnswer(BaseModel):
    count: int


def exercise_muse_wire_constraints():
    requests = []

    def capture(request):
        requests.append(json.loads(request.content))
        return httpx.Response(200, json={
            "model": requests[-1]["model"],
            "choices": [{"index": 0, "finish_reason": "stop",
                         "message": {"role": "assistant", "content": '{"count":2}'}}],
        })

    parameters = {"type": "object", "properties": {"strict": {"type": "boolean"}}, "required": ["strict"]}
    tool = {"type": "function", "function": {"name": "lookup", "parameters": parameters, "strict": True}}
    with httpx.Client(transport=httpx.MockTransport(capture)) as client, patch(
        "llm.ssrf_safe_transport.create_ssrf_safe_http_client", return_value=client,
    ), patch("llm.ssrf_safe_transport.create_ssrf_safe_async_http_client", return_value=httpx.AsyncClient()):
        def model(name):
            return LLMFactory.create_llm(name, "openai_compatible", "placeholder", ai_base_url="https://example.org/v1")

        muse = model("Muse-Glimmer-1.5-30B-NInfer-3090")
        for choice in ("required", "lookup", "auto"):
            muse.bind_tools([tool], tool_choice=choice, parallel_tool_calls=False).invoke("Read")
        muse.invoke("Read", extra_body={"tools": [tool], "parallel_tool_calls": False,
                                        "tool_choice": "required", "response_format": {"type": "json_object"}})
        for body in requests:
            assert body["tool_choice"] == "auto"
            assert body["tools"] == [{"type": "function", "function": {"name": "lookup", "parameters": parameters}}]
        assert "lookup" in requests[1]["messages"][0]["content"]
        result = muse.with_structured_output(MuseAnswer, include_raw=True).invoke("Count")
        assert result["parsed"] == MuseAnswer(count=2) and result["parsing_error"] is None
        assert "count" in requests[-1]["messages"][0]["content"]
        assert len(requests) == 5
        assert all("response_format" not in r and "parallel_tool_calls" not in r for r in requests)
        model("other-model").bind_tools([tool], tool_choice="required", parallel_tool_calls=False).invoke("Read")
        assert requests[-1]["tool_choice"] == "required" and requests[-1]["parallel_tool_calls"] is False
        assert requests[-1]["tools"][0]["function"]["strict"] is True


async def exercise_muse_serialization_and_terminal_deferral():
    from langchain.agents.middleware.types import ModelResponse
    from langchain.agents.structured_output import ToolStrategy
    from langchain_core.messages import AIMessage
    from service.agent.recursive_mcp_agent import MuseToolMiddleware

    async def exercise():
        agent = MuseToolMiddleware()
        active = 0

        async def read(value):
            nonlocal active
            active += 1
            assert active == 1
            await asyncio.sleep(0)
            active -= 1
            return value

        assert await asyncio.gather(*(agent.awrap_tool_call(i, read) for i in range(3))) == [0, 1, 2]

        async def mixed(_):
            return ModelResponse(result=[AIMessage(content="", tool_calls=[
                {"name": "lookup", "args": {}, "id": "read"},
                {"name": "MuseAnswer", "args": {"count": 1}, "id": "premature"},
            ])], structured_response=MuseAnswer(count=1))

        response = await agent.awrap_model_call(SimpleNamespace(response_format=ToolStrategy(MuseAnswer)), mixed)
        assert response.structured_response is None
        assert [c["id"] for c in response.result[0].tool_calls] == ["read"]

    await exercise()


async def exercise_stage_one_full_graph_budget(model_id="offline"):
    from mcp_use import MCPClient
    from service.agent.recursive_mcp_agent import RecursiveMCPAgent, agent_graph_recursion_limit

    reads = []
    calls = []
    exploration_turns = 12

    @tool
    def read_source(path: str) -> str:
        """Read one source excerpt."""
        reads.append(path)
        return "Source evidence"

    async def respond(request):
        body = json.loads(request.content)
        calls.append(body)
        turn = len(calls)
        if turn <= exploration_turns:
            assert not any("Submit the completed review now" in (m.get("content") or "") for m in body["messages"])
            if turn == 1:
                assert body["tool_choice"] == {"type": "function", "function": {"name": "read_source"}}
            names = ["read_source"] * 3
            arguments = [{"path": f"example-{turn}-{i}.py"} for i in range(3)]
        else:
            assert [t["function"]["name"] for t in body["tools"]] == ["FileReviewBatchOutput"]
            assert body["tool_choice"]["function"]["name"] == "FileReviewBatchOutput"
            messages = body["messages"]
            if model_id == "muse-glimmer-1.5-30b-nvfp4":
                assert messages[-1]["role"] == "user"
                assert "FileReviewBatchOutput exactly once" in messages[-1]["content"]
                messages = messages[:-1]
                rejected, = [c for m in messages for c in m.get("tool_calls", []) if c["id"] == "broken"]
                assert json.loads(rejected["function"]["arguments"]) == {}
                error, = [m for m in messages if m.get("tool_call_id") == "broken"]
                assert "malformed or truncated" in error["content"]
            assert messages[-1]["role"] == "tool"
            if turn == exploration_turns + 2:
                assert "schema validation" in messages[-1]["content"]
            names = ["FileReviewBatchOutput"]
            review = {"file": "a.py"}
            if turn == exploration_turns + 2:
                review["analysis_summary"] = "Checked source"
            arguments = [{"reviews": {" a.py": review}}]
        tool_calls = [
            dict(type="function", id=f"call-{turn}-{i}",
                 function=dict(name=name, arguments=json.dumps(args)))
            for i, (name, args) in enumerate(zip(names, arguments))
        ]
        if model_id == "muse-glimmer-1.5-30b-nvfp4" and turn == exploration_turns:
            tool_calls.append(dict(type="function", id="broken",
                                   function=dict(name="read_source", arguments='{"path": "unfinished')))
        return httpx.Response(200, json={
            "id": f"offline-{turn}", "model": "offline",
            "choices": [{"index": 0, "finish_reason": "tool_calls",
                         "message": {"role": "assistant", "tool_calls": tool_calls}}],
        })

    async with httpx.AsyncClient(transport=httpx.MockTransport(respond)) as http:
        schema = FileReviewBatchOutput.for_paths(["a.py"])
        agent = RecursiveMCPAgent(
            llm=ChatOpenAI(api_key="offline-test-key", model=model_id, http_async_client=http, max_retries=0),
            client=MCPClient(), max_steps=exploration_turns,
            recursion_limit=agent_graph_recursion_limit(exploration_turns, structured_output=True),
            output_schema=schema, preloaded_tools=[read_source], initial_required_tool_name="read_source",
            memory_enabled=False, usage_stage="stage_1",
        )
        items = [item async for item in agent.stream("Review a.py", manage_connector=False)]
    assert len(reads) == 36
    assert len(calls) == 14
    assert [item.reviews[0].file for item in items if isinstance(item, schema)] == ["a.py"]


async def main():
    await exercise_stage_one_full_graph_budget()
    await exercise_stage_one_full_graph_budget("muse-glimmer-1.5-30b-nvfp4")
    await exercise_muse_serialization_and_terminal_deferral()
    await exercise_native_stage_two_limits()
    await exercise_native_openai_review()
    await exercise_native_openrouter_routing()
    await exercise_lost_provider_response()
    await exercise_openrouter_exploration()
    for model_type in (ChatOpenAI, ChatOpenRouter):
        for correction in (None, 'repository', 'schema'):
            await exercise(model_type, correction)
    await exercise_saved_context_description()
    await exercise_compatible_recovery()
    for streaming in (False, True):
        await exercise(ChatRunware, 'repository', 'https://api.runware.ai/v1', streaming=streaming)
    await exercise(ChatRunware, None, 'https://api.runware.ai/v1', model_id='openai:gpt@6-luna')
    await exercise_runware_responses()
    print('Real SDK terminal tools, normalization, correction and saved-context description passed; 0 network/model calls')

exercise_muse_wire_constraints()
asyncio.run(asyncio.wait_for(main(), timeout=15))
