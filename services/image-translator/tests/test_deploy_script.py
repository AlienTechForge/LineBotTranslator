"""scripts/deploy.sh hands the Google credentials to the container only when OCR_ENGINE is google (docker and curl are fakes)."""

import os
import shutil
import subprocess
from pathlib import Path

import pytest

SCRIPT = Path(__file__).resolve().parents[3] / "scripts" / "deploy.sh"
pytestmark = pytest.mark.skipif(
    not SCRIPT.exists() or shutil.which("bash") is None, reason="needs the whole repository and bash"
)

CREDENTIALS = '{"type": "service_account"}'
REQUIRED = {
    "IMAGE": "example.test/bot@sha256:0",
    "LINE_BOT_CHANNEL_TOKEN": "t",
    "LINE_BOT_CHANNEL_SECRET": "s",
    "MONGODB_URI": "mongodb://example.test",
    "MONGODB_DATABASE": "d",
    "OPEN_ROUTE_API_KEY": "o",
    "ANTHROPIC_API_KEY": "a",
    "VALIDATE_OPENROUTER_REMOTE": "false",
}
# One line per call; a copy of the --env-file and of the credentials that arrive on standard input. No container exists yet.
DOCKER = """#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$FAKE_DIR/calls"
[[ "$1 $2" == "container inspect" ]] && exit 1
if [[ "$1" == inspect ]]; then
    case "$3" in *Running*) echo true ;; *) echo healthy ;; esac
fi
[[ "$1 $2 $3" == "run --rm -i" ]] && cat > "$FAKE_DIR/credentials"
while (( $# )); do [[ "$1" == --env-file ]] && cp "$2" "$FAKE_DIR/env"; shift; done
exit 0
"""


@pytest.fixture
def deploy(tmp_path):
    (tmp_path / "bin").mkdir()
    docker = tmp_path / "bin" / "docker"
    docker.write_text(DOCKER)
    docker.chmod(0o755)

    def run(**settings):
        env = {"PATH": f"{tmp_path / 'bin'}{os.pathsep}{os.environ['PATH']}", "HOME": str(tmp_path), "FAKE_DIR": str(tmp_path)}
        env |= {k: v for k, v in (REQUIRED | settings).items() if v is not None}
        done = subprocess.run(["bash", str(SCRIPT)], env=env, capture_output=True, text=True, timeout=60)
        files = {n: (tmp_path / n).read_text() if (tmp_path / n).exists() else "" for n in ("calls", "env", "credentials")}
        return done, files["calls"], files["env"].splitlines(), files["credentials"]

    return run


@pytest.mark.parametrize("engine", [None, "", "rapidocr"])
@pytest.mark.parametrize("credentials", [None, CREDENTIALS])
def test_the_local_engine_needs_no_google_credentials_and_the_container_gets_none(deploy, engine, credentials):
    done, calls, env, stored = deploy(OCR_ENGINE=engine, GOOGLE_CREDENTIALS_JSON=credentials)
    assert done.returncode == 0, done.stderr
    assert "run -d" in calls and "linebot-translator-secrets" not in calls and "/run/secrets" not in calls
    assert not [line for line in env if "GOOGLE" in line and "TIMEOUT" not in line] and stored == ""
    assert "OCR_ENGINE=rapidocr" in env and "ANTHROPIC_API_KEY=a" in env


def test_google_stores_and_mounts_the_credentials_as_before(deploy):
    done, calls, env, stored = deploy(OCR_ENGINE="google", GOOGLE_CREDENTIALS_JSON=CREDENTIALS)
    assert done.returncode == 0, done.stderr
    assert "volume create linebot-translator-secrets" in calls and stored == CREDENTIALS
    assert "-v linebot-translator-secrets:/run/secrets:ro" in calls
    assert "GOOGLE_APPLICATION_CREDENTIALS=/run/secrets/linebot.json" in env and "OCR_ENGINE=google" in env


@pytest.mark.parametrize(
    "settings, missing",
    [
        ({"OCR_ENGINE": "google"}, "GOOGLE_CREDENTIALS_JSON"),
        ({"ANTHROPIC_API_KEY": None}, "ANTHROPIC_API_KEY"),
        ({"OCR_ENGINE": "google", "GOOGLE_CREDENTIALS_JSON": CREDENTIALS, "ANTHROPIC_API_KEY": None}, "ANTHROPIC_API_KEY"),
    ],
)
def test_a_missing_key_stops_the_deployment_before_it_touches_docker(deploy, settings, missing):
    done, calls, _, _ = deploy(**settings)
    assert done.returncode == 1 and f"Required runtime setting is missing: {missing}" in done.stderr and calls == ""


CLOUDFLARE = {"CLOUDFLARE_AI_TOKEN": "c", "CLOUDFLARE_ACCOUNT_ID": "i"}


@pytest.mark.parametrize("groq", [None, "", "g"])
def test_the_free_route_needs_the_keys_of_its_first_provider_only(deploy, groq):
    done, _, env, _ = deploy(IMAGE_LLM_PROVIDERS="cloudflare, Groq", ANTHROPIC_API_KEY=None, GROQ_API_KEY=groq, **CLOUDFLARE)
    assert done.returncode == 0, done.stderr
    assert "CLOUDFLARE_AI_TOKEN=c" in env and "CLOUDFLARE_ACCOUNT_ID=i" in env and "IMAGE_LLM_PROVIDERS=cloudflare, Groq" in env
    assert ("GROQ_API_KEY is not set: groq is not used" in done.stdout) is not bool(groq)


@pytest.mark.parametrize(
    "settings, problem",
    [
        ({"IMAGE_LLM_PROVIDERS": "cloudflare,groq", "CLOUDFLARE_AI_TOKEN": "c"}, "setting is missing: CLOUDFLARE_ACCOUNT_ID"),
        ({"IMAGE_LLM_PROVIDERS": "groq,cloudflare", **CLOUDFLARE}, "setting is missing: GROQ_API_KEY"),
        ({"IMAGE_LLM_PROVIDERS": "cloudfare"}, "unknown provider: cloudfare"),
    ],
)
def test_a_free_route_that_cannot_work_stops_the_deployment(deploy, settings, problem):
    done, calls, _, _ = deploy(**settings)
    assert done.returncode == 1 and problem in done.stderr and calls == ""


def test_no_key_of_the_pictures_is_needed_when_they_are_off(deploy):
    done, calls, _, _ = deploy(OCR_ENABLED="false", OCR_ENGINE="google", ANTHROPIC_API_KEY=None)
    assert done.returncode == 0 and "linebot-translator-secrets" not in calls


def test_the_settings_of_the_engine_and_the_policy_reach_the_container(deploy):
    _, _, env, _ = deploy(OCR_THREADS="2", V1_DEFAULT_POLICY="a_then_b")
    assert "OCR_THREADS=2" in env and "V1_DEFAULT_POLICY=a_then_b" in env
