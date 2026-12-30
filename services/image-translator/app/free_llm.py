"""The free route of the model calls: OpenAI-compatible chat completions instead of the Anthropic API.

`IMAGE_LLM_PROVIDERS` picks the route: `anthropic` (the default), or the free providers in the order they are asked
(`cloudflare,groq`). `claude_units.create_message` is the only caller, so the planner, the judge and the Mode C
translator all follow the setting. The callers keep building the Anthropic request and reading the Anthropic answer;
this module translates both.

A provider without its key is passed over, and a provider that fails hands the call to the next one. Both providers
are used on their free plan, where a call above the daily allowance is refused and never billed: `claude_units.price_for`
counts their models at 0.
"""

from __future__ import annotations

import logging
import os
from dataclasses import dataclass, field
from types import SimpleNamespace

import httpx2

from . import deadline
from .config import get_settings
from .models import ModeError
from .openrouter import send
from .redaction import redact

log = logging.getLogger("lab.free-llm")
logging.getLogger("httpx2").setLevel(logging.WARNING)  # its INFO lines carry whole URLs (the Cloudflare account id)

CALL_TIMEOUT_S = 150.0  # of one call: a full page takes over a minute, and a provider that hangs must leave time for the next one
RETRY_WAIT_S = 1.0  # before the one retry, when the provider does not say how long
MAX_RETRY_WAIT_S = 65.0  # the longest `retry-after` that is waited for: Groq counts its tokens per minute
MAX_MESSAGE_CHARS = 300

# These models indent their JSON, and every blank is a token that takes time and allowance.
ONE_LINE = "\n\nWrite the JSON on one line: no indentation, no line breaks and no spaces between the fields."

STOP_REASONS = {"stop": "end_turn", "length": "max_tokens", "content_filter": "refusal"}


@dataclass(frozen=True)
class Provider:
    url: str  # may name an environment variable in braces
    env: tuple[str, ...]  # what must be set; the first one is the key
    model: str  # the setting (config.Settings) that names the model
    max_tokens: int
    extra: dict = field(default_factory=dict)  # turns the reasoning off: it multiplies the time and the allowance used

    def missing(self) -> list[str]:
        return [name for name in self.env if not os.environ.get(name, "").strip()]


PROVIDERS = {
    "cloudflare": Provider(
        url="https://api.cloudflare.com/client/v4/accounts/{CLOUDFLARE_ACCOUNT_ID}/ai/v1/chat/completions",
        env=("CLOUDFLARE_AI_TOKEN", "CLOUDFLARE_ACCOUNT_ID"),
        model="cloudflare_ai_model",
        max_tokens=16000,
        extra={"chat_template_kwargs": {"enable_thinking": False}},
    ),
    "groq": Provider(
        url="https://api.groq.com/openai/v1/chat/completions",
        env=("GROQ_API_KEY",),
        model="groq_model",
        max_tokens=1000,  # the free plan allows 1000 output tokens a minute and refuses a request that asks for more
        extra={"reasoning_effort": "none"},
    ),
}


class ProviderError(Exception):
    """One provider did not answer; the text says why."""


def enabled() -> bool:
    return bool(get_settings().free_llm_providers)


def is_free(model: str) -> bool:
    """True for a model name this module reported: `<provider>:<model>`."""
    return model.partition(":")[0] in PROVIDERS


def require_key() -> None:
    names = get_settings().free_llm_providers
    if all(PROVIDERS[name].missing() for name in names):
        raise ModeError("; ".join(f"{name}: {', '.join(PROVIDERS[name].missing())} is not set" for name in names))


def _content(blocks) -> list[dict] | str:
    if isinstance(blocks, str):
        return blocks
    parts = []
    for block in blocks:
        if block["type"] == "image":
            source = block["source"]
            url = f"data:{source['media_type']};base64,{source['data']}"
            parts.append({"type": "image_url", "image_url": {"url": url}})
        else:
            parts.append({"type": "text", "text": block["text"]})
    return parts


def _body(provider: Provider, kwargs: dict) -> dict:
    """The chat completions request that says the same as the Anthropic one in `kwargs`."""
    schema = kwargs["output_config"]["format"]["schema"]
    return {
        "model": getattr(get_settings(), provider.model),
        "messages": [
            {"role": "system", "content": kwargs["system"] + ONE_LINE},
            *({"role": m["role"], "content": _content(m["content"])} for m in kwargs["messages"]),
        ],
        "temperature": 0,  # the same picture gets the same translation
        "max_completion_tokens": min(kwargs["max_tokens"], provider.max_tokens),
        "response_format": {"type": "json_schema", "json_schema": {"name": "answer", "strict": True, "schema": schema}},
        **provider.extra,
    }


def _error_message(response) -> str:
    """What the provider says is wrong: `errors[0].message` (Cloudflare) or `error.message` (OpenAI style)."""
    try:
        body = response.json()
        found = (body.get("errors") or [None])[0] or body.get("error") or body
        text = str(found.get("message") or found) if isinstance(found, dict) else str(found)
    except Exception:  # noqa: BLE001 - not JSON
        text = response.text
    return " ".join(text.split())[:MAX_MESSAGE_CHARS]


def _wait_s(response, last: bool) -> float | None:
    """The seconds before the one retry; None = do not retry. While another provider is left, nobody waits long."""
    if response is None:
        return RETRY_WAIT_S  # no connection
    if response.status_code not in (408, 429) and response.status_code < 500:
        return None  # 400, 401, 402, 403: the same request gets the same answer
    try:
        asked = float(response.headers.get("retry-after", ""))
    except ValueError:
        asked = RETRY_WAIT_S
    return asked if asked <= (MAX_RETRY_WAIT_S if last else RETRY_WAIT_S) else None


def _answer(name: str, model: str, response) -> SimpleNamespace:
    """The Anthropic-shaped answer the callers read."""
    try:
        body = response.json()
        choice = body["choices"][0]
        text = choice["message"].get("content")
        usage = body.get("usage") or {}
        tokens = int(usage.get("prompt_tokens") or 0), int(usage.get("completion_tokens") or 0)
    except (ValueError, KeyError, IndexError, TypeError, AttributeError) as exc:
        raise ProviderError(f"an answer without a message ({type(exc).__name__})") from exc
    reason = choice.get("finish_reason")
    if reason == "length":
        raise ProviderError(f"the answer was cut after {tokens[1]} output tokens")
    if not text:
        raise ProviderError(f"an empty answer (finish_reason={reason})")
    return SimpleNamespace(
        content=[SimpleNamespace(type="text", text=text)],
        stop_reason=STOP_REASONS.get(reason, reason),
        usage=SimpleNamespace(input_tokens=tokens[0], output_tokens=tokens[1]),
        model=f"{name}:{model}",
    )


def _client(timeout_s: float) -> httpx2.Client:
    return httpx2.Client(timeout=httpx2.Timeout(timeout_s, connect=min(15.0, timeout_s)))


def _ask(name: str, kwargs: dict, timeout_s: float, last: bool) -> SimpleNamespace:
    provider = PROVIDERS[name]
    body = _body(provider, kwargs)
    url = provider.url.format_map(os.environ)
    headers = {"Authorization": f"Bearer {os.environ[provider.env[0]].strip()}"}
    for retry in (True, False):
        response = None
        try:
            with _client(deadline.remaining(min(timeout_s, CALL_TIMEOUT_S))) as client:
                response = send(client, "POST", url, headers=headers, json=body)
        except httpx2.TimeoutException as exc:
            raise ProviderError(f"no answer in time ({type(exc).__name__})") from exc
        except httpx2.HTTPError as exc:
            problem = f"connection error ({type(exc).__name__})"
        else:
            if response.status_code == 200:
                return _answer(name, body["model"], response)
            problem = f"HTTP {response.status_code}: {_error_message(response)}"
        wait_s = _wait_s(response, last)
        if not retry or wait_s is None:
            raise ProviderError(problem)
        log.warning("stage=free-llm provider=%s failed (%s), one retry in %.1f s", name, redact(problem), wait_s)
        deadline.sleep(wait_s)
    raise AssertionError("unreachable")


def create(kwargs: dict, timeout_s: float) -> tuple[SimpleNamespace, str, list[str]]:
    """(answer, provider that gave it, one line per provider that did not)."""
    require_key()
    names = [name for name in get_settings().free_llm_providers if not PROVIDERS[name].missing()]
    failed: list[str] = []
    for name in names:
        try:
            return _ask(name, kwargs, timeout_s, last=name == names[-1]), name, failed
        except ProviderError as exc:
            failed.append(f"{name}: {redact(str(exc))}")
            log.warning("stage=free-llm provider failed: %s", failed[-1])
    raise ModeError("no free model answered: " + " | ".join(failed))
