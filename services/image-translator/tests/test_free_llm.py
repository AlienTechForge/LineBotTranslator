"""The free route (IMAGE_LLM_PROVIDERS): the request it sends, the provider chain, the price 0 and the errors it reports."""

import json
import logging

import httpx2
import pytest
from policy_rig import judged
from scenario import ocr, png_of_size
from test_policy import PLAN, rig

from app import budget, claude_units, deadline, free_llm, judge
from app.config import get_settings
from app.imaging import load_image
from app.models import ModeError

CLOUDFLARE = {"CLOUDFLARE_AI_TOKEN": "cf-test-token-123456", "CLOUDFLARE_ACCOUNT_ID": "0123456789abcdef"}
GROQ = {"GROQ_API_KEY": "gsk-test-key-123456"}
SCHEMA = {"type": "object", "additionalProperties": False, "required": ["a"], "properties": {"a": {"type": "string"}}}
KWARGS = {
    "model": "claude-sonnet-5-5", "max_tokens": 32000, "system": "Translate.",
    "messages": [{"role": "user", "content": [
        {"type": "image", "source": {"type": "base64", "media_type": "image/jpeg", "data": "QUJD"}},
        {"type": "text", "text": "the words"},
    ]}],
    "output_config": {"format": {"type": "json_schema", "schema": SCHEMA}, "effort": "high"},
}  # fmt: skip


def chat(text='{"a": "b"}', finish="stop", **message):
    choice = {"finish_reason": finish, "message": {"role": "assistant", "content": text, **message}}
    return httpx2.Response(200, json={"choices": [choice], "usage": {"prompt_tokens": 900, "completion_tokens": 70}})


@pytest.fixture
def api(monkeypatch):
    """Both providers with a key; `answers` maps the provider to its responses, in order (the last one repeats)."""
    for name, value in {**CLOUDFLARE, **GROQ, "IMAGE_LLM_PROVIDERS": "cloudflare,groq"}.items():
        monkeypatch.setenv(name, value)
    seen, waits, answers = [], [], {"cloudflare": [chat()], "groq": [chat()]}

    def transport(request: httpx2.Request) -> httpx2.Response:
        name = "groq" if "groq" in request.url.host else "cloudflare"
        seen.append((name, request, json.loads(request.content)))
        queue = answers[name]
        out = queue.pop(0) if len(queue) > 1 else queue[0]
        if isinstance(out, Exception):
            raise out
        return out

    monkeypatch.setattr(free_llm, "_client", lambda timeout_s: httpx2.Client(transport=httpx2.MockTransport(transport)))
    monkeypatch.setattr(deadline, "sleep", waits.append)

    class Api:
        def names(self):
            return [name for name, _, _ in seen]

    out = Api()
    out.seen, out.waits, out.answers = seen, waits, answers
    return out


def call():
    return claude_units.create_message(claude_units.open_client(), KWARGS)


def test_the_setting_picks_the_route(monkeypatch):
    for value, expected in (
        (None, ()), ("anthropic", ()), ("nonsense", ()), ("cloudflare", ("cloudflare",)),
        (" Groq , cloudflare,groq,", ("groq", "cloudflare")),
    ):  # fmt: skip
        monkeypatch.delenv("IMAGE_LLM_PROVIDERS", raising=False)
        if value is not None:
            monkeypatch.setenv("IMAGE_LLM_PROVIDERS", value)
        assert get_settings().free_llm_providers == expected and free_llm.enabled() is bool(expected)


def test_the_request_says_the_same_in_the_openai_format(api):
    response, form, failed = call()
    name, request, body = api.seen[0]
    assert str(request.url) == "https://api.cloudflare.com/client/v4/accounts/0123456789abcdef/ai/v1/chat/completions"
    assert request.headers["authorization"] == "Bearer cf-test-token-123456"
    assert body["model"] == "@cf/google/gemma-4-26b-a4b-it" and body["chat_template_kwargs"] == {"enable_thinking": False}
    assert body["messages"][0]["role"] == "system" and body["messages"][0]["content"].startswith("Translate.")
    assert body["messages"][1]["content"] == [
        {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64,QUJD"}}, {"type": "text", "text": "the words"},
    ]  # fmt: skip
    assert body["response_format"]["type"] == "json_schema" and body["response_format"]["json_schema"]["schema"] == SCHEMA
    assert body["max_completion_tokens"] == 16000
    assert (form, failed, api.names()) == ("cloudflare", [], ["cloudflare"])
    assert (response.content[0].text, response.stop_reason) == ('{"a": "b"}', "end_turn")
    assert (response.usage.input_tokens, response.usage.output_tokens) == (900, 70)
    assert response.model == "cloudflare:@cf/google/gemma-4-26b-a4b-it"


@pytest.mark.parametrize("status", [400, 401, 402, 403])
def test_a_refused_request_is_sent_once_and_goes_to_the_next_provider(api, status):
    api.answers["cloudflare"] = [httpx2.Response(status, json={"errors": [{"message": "AiError: no such model", "code": 5007}]})]
    response, form, failed = call()
    assert api.names() == ["cloudflare", "groq"] and api.waits == [] and form == "groq"
    assert failed == [f"cloudflare: HTTP {status}: AiError: no such model"]
    body = api.seen[1][2]
    assert body["model"] == "qwen/qwen3.8-27b" and body["reasoning_effort"] == "none" and "chat_template_kwargs" not in body
    assert api.seen[1][1].headers["authorization"] == "Bearer gsk-test-key-123456" and body["max_completion_tokens"] == 1000


@pytest.mark.parametrize("problem", [
    httpx2.Response(503, text="busy"), httpx2.Response(429, json={"errors": [{"message": "Capacity temporarily exceeded"}]}),
    httpx2.ConnectError("no route"),
])  # fmt: skip
def test_a_short_failure_is_retried_once(api, problem):
    api.answers["cloudflare"] = [problem, chat()]
    _, form, failed = call()
    assert (form, failed, api.names(), api.waits) == ("cloudflare", [], ["cloudflare"] * 2, [free_llm.RETRY_WAIT_S])


def test_only_the_last_provider_is_waited_for(api):
    limited = httpx2.Response(429, headers={"retry-after": "40"}, json={"error": {"message": "Rate limit reached"}})
    api.answers["cloudflare"], api.answers["groq"] = [limited], [limited, chat()]
    assert call()[1] == "groq"
    assert api.names() == ["cloudflare", "groq", "groq"] and api.waits == [40.0]


@pytest.mark.parametrize("useless, why", [
    (chat(finish="length"), "cut after 70 output tokens"), (chat(text=None), "an empty answer"),
    (httpx2.Response(200, json={"choices": []}), "without a message"), (httpx2.ReadTimeout("slow"), "no answer in time"),
])  # fmt: skip
def test_an_answer_that_cannot_be_used_goes_to_the_next_provider(api, useless, why):
    api.answers["cloudflare"] = [useless]
    _, form, failed = call()
    assert form == "groq" and api.names() == ["cloudflare", "groq"] and why in failed[0]


def test_when_nobody_answers_the_error_names_every_reason_and_no_secret(api, caplog):
    api.answers["cloudflare"] = [httpx2.Response(429, json={"errors": [{"message": "You have used up your daily free allocation"}]})]
    api.answers["groq"] = [httpx2.Response(401, json={"error": {"message": "Invalid API Key gsk-test-key-123456"}})]
    with caplog.at_level(logging.INFO), pytest.raises(ModeError) as error:
        call()
    for said in (str(error.value), caplog.text):
        assert "HTTP 429: You have used up your daily free allocation" in said and "HTTP 401: Invalid API Key ***" in said
        assert "gsk-test" not in said and "cf-test" not in said and "0123456789abcdef" not in said


def test_a_provider_without_a_key_is_passed_over_and_no_key_at_all_is_an_error(api, monkeypatch):
    monkeypatch.delenv("CLOUDFLARE_ACCOUNT_ID")
    assert call()[1] == "groq" and api.names() == ["groq"]
    monkeypatch.setenv("GROQ_API_KEY", " ")
    with pytest.raises(ModeError, match="CLOUDFLARE_ACCOUNT_ID is not set; groq: GROQ_API_KEY is not set"):
        call()


def test_a_free_model_costs_nothing_and_a_claude_model_keeps_its_price():
    assert claude_units.estimate_cost("cloudflare:@cf/google/gemma-4-26b-a4b-it", 5000, 2000) == 0.0
    assert claude_units.estimate_cost("groq:qwen/qwen3.8-27b", 5000, 2000) == 0.0
    assert claude_units.estimate_cost("claude-sonnet-5-5", 1_000_000, 0) == 2.0
    assert claude_units.price_for("@cf/google/gemma-4-26b-a4b-it") is None  # not reported by the free route


def test_the_planner_and_the_judge_run_on_the_free_route_at_no_cost(api):
    source = ocr("TONKATSU")
    unit = {
        "word_ids": [w.id for w in source.words], "source_text": "TONKATSU", "translation": "炸豬排", "direction": "horizontal",
        "rotated": False, "role": "label", "keep": False, "notes": "", "short": "", "align": "left", "weight": "regular",
        "importance": "major", "group": "",
    }  # fmt: skip
    verdict = {"usability": 0.9, "coverage": 1, "legibility_issues": [], "structure_issues": [], "altered_numbers": [],
               "untranslated": [], "mistranslated": [], "summary": "fine"}  # fmt: skip
    api.answers["cloudflare"] = [chat(json.dumps({"units": [unit]})), chat(json.dumps(verdict))]
    png = png_of_size((80, 60))
    image = load_image(png)
    plan = claude_units.request_units(image, source, "zh-TW")
    record = judge.judge_output(source, image.pil, png, "zh-TW")
    assert [u.translation for u in plan.units] == ["炸豬排"] and plan.cost_usd == 0.0 and plan.fallback_form == "cloudflare"
    assert record["status"] == "ok" and record["cost_usd"] == 0.0
    assert plan.served_model == record["served_model"] == "cloudflare:@cf/google/gemma-4-26b-a4b-it"
    assert [part["type"] for part in api.seen[1][2]["messages"][1]["content"]] == ["text", "image_url", "text", "image_url", "text"]


def test_a_used_up_anthropic_budget_does_not_stop_the_free_route(monkeypatch, tmp_path):
    monkeypatch.setenv("ANTHROPIC_MONTHLY_BUDGET_USD", "0.05")
    step = {"units": PLAN, "judge": judged(0.95, cost=0.0), "plan_cost": 0.0}
    r = rig(monkeypatch, tmp_path, a=[step, step])
    budget.add(anthropic_usd=1.0)
    assert r.run("a_only").reason == "anthropic_budget"
    monkeypatch.setenv("IMAGE_LLM_PROVIDERS", "cloudflare")
    out = r.run("a_only")
    assert out.reason == "a_pass" and out.costs["total_usd"] == 0.0 and out.warnings == []
    assert r.spent()["anthropic_usd"] == 1.0


def test_only_a_taiwan_target_gets_the_taiwan_wording():
    note = claude_units.STYLE_NOTES["zh-TW"]
    assert note in claude_units.build_user_text("zh-TW", 10, 10, "w1 0 0 5 5 a", "feedback")
    assert note not in claude_units.build_user_text("zh-CN", 10, 10, "w1 0 0 5 5 a")
