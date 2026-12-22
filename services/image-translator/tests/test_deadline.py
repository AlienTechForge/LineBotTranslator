"""The time limit of a request reaches its waits, retries and external calls, and every slot comes back."""

import socketserver
import threading
import time

import anthropic
import httpx2
import pytest
from fastapi.testclient import TestClient
from scenario import ocr, png_of_size

from app import claude_units, deadline, jobs, judge, openrouter, policy, vision
from app.config import MAX_CONCURRENT_CLAUDE, MAX_CONCURRENT_GENERATIONS
from app.imaging import load_image
from app.main import create_app

HEADERS = {"X-Service-Token": "service-secret-token"}


@pytest.fixture
def slow_provider(monkeypatch):
    """A real HTTP server that never finishes its answer. `dribble`: it keeps sending blanks, as OpenRouter does."""
    state = {"dribble": False, "open": 0, "calls": 0}
    stop = threading.Event()

    class Handler(socketserver.BaseRequestHandler):
        def handle(self):
            state["calls"] += 1
            state["open"] += 1
            try:
                self.request.recv(65536)
                if state["dribble"]:
                    self.request.sendall(b"HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n")
                while not stop.wait(0.05):
                    if state["dribble"]:
                        self.request.sendall(b"1\r\n \r\n")
                    elif self.request.recv(65536) == b"":
                        return  # the caller hung up
            except OSError:
                pass
            finally:
                state["open"] -= 1

    class Server(socketserver.ThreadingTCPServer):
        daemon_threads = True

    server = Server(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setattr(openrouter, "BASE_URL", f"http://127.0.0.1:{server.server_address[1]}")
    monkeypatch.setenv("OPENROUTER_API_KEY", "or-test-key-123456")
    yield state
    stop.set()
    server.shutdown()
    server.server_close()


def picture():
    return load_image(png_of_size((80, 60)))


def free_slots(semaphore) -> int:
    return semaphore._value


@pytest.mark.parametrize("dribble", [False, True])
def test_a_hanging_generation_ends_at_the_limit_and_frees_its_slot(slow_provider, monkeypatch, tmp_path, dribble):
    slow_provider["dribble"] = dribble
    for name, value in {
        "LAB_DATA_DIR": str(tmp_path), "SERVICE_TOKEN": "service-secret-token", "MODE_B_MIN_REMAINING_S": "0",
    }.items():  # fmt: skip
        monkeypatch.setenv(name, value)
    monkeypatch.setattr(vision, "ocr_words", lambda *a: ocr("TONKATSU", size=(80, 60)))

    started = time.monotonic()
    answer = TestClient(create_app()).post(
        "/v1/translations", headers=HEADERS, files={"image": ("a.png", png_of_size((80, 60)), "image/png")},
        data={"target_lang": "en", "policy": "b_only", "timeout_s": "11"},
    )  # fmt: skip

    assert time.monotonic() - started < 5  # 11 s minus the 10 s margin, not the 600 s of the lab
    assert answer.status_code == 200 and answer.json()["status"] == "error"
    assert slow_provider["calls"] == 1  # no other route, no retry
    assert free_slots(jobs.GENERATION_SLOTS) == MAX_CONCURRENT_GENERATIONS
    until = time.monotonic() + 2
    while slow_provider["open"] and time.monotonic() < until:
        time.sleep(0.02)
    assert slow_provider["open"] == 0  # the connection is closed: no local work is left behind


def claude(monkeypatch, handler):
    """The real SDK over a mocked transport."""
    monkeypatch.setenv("ANTHROPIC_API_KEY", "test-anthropic-key-0000000000")
    return anthropic.Anthropic(
        max_retries=0, http_client=anthropic.DefaultHttpxClient(transport=httpx2.MockTransport(handler))
    )


KWARGS = {"model": "claude-sonnet-5-5", "max_tokens": 10, "messages": [{"role": "user", "content": "x"}]}


def failure(status, **headers):
    return httpx2.Response(status, headers=headers, json={"type": "error", "error": {"type": "api_error", "message": "x"}})


def test_a_long_retry_after_is_not_slept_through(monkeypatch):
    calls = []
    client = claude(monkeypatch, lambda req: calls.append(req) or failure(429, **{"retry-after": "300"}))
    started = time.monotonic()
    with deadline.until(started + 30), pytest.raises(deadline.DeadlineExceeded):
        claude_units.create_message(client, KWARGS)
    assert time.monotonic() - started < 2 and len(calls) == 1
    assert free_slots(claude_units.CLAUDE_SLOTS) == MAX_CONCURRENT_CLAUDE


def test_transient_claude_errors_are_still_retried_twice_each_with_less_time(monkeypatch):
    timeouts = []

    def handler(request):
        timeouts.append(request.extensions["timeout"]["read"])
        return failure(529)

    client = claude(monkeypatch, handler)
    with deadline.until(time.monotonic() + 30), pytest.raises(claude_units.ModeError, match="529"):
        claude_units.create_message(client, KWARGS, timeout_s=180)
    assert len(timeouts) == 3 and 30 >= timeouts[0] > timeouts[1] > timeouts[2] > 25


def test_a_rejected_request_is_not_retried(monkeypatch):
    calls = []
    client = claude(monkeypatch, lambda req: calls.append(req) or failure(401))
    with pytest.raises(claude_units.ModeError, match="401"):
        claude_units.create_message(client, KWARGS)
    assert len(calls) == 1


def test_waiting_for_a_slot_ends_at_the_limit():
    slots = threading.BoundedSemaphore(1)
    with deadline.slot(slots):
        with deadline.until(time.monotonic() + 0.1), pytest.raises(deadline.DeadlineExceeded):
            with deadline.slot(slots):
                pytest.fail("the slot was taken")
    assert free_slots(slots) == 1


def test_without_a_limit_the_lab_keeps_its_timeouts():
    assert deadline.remaining(600.0) == 600.0


def test_the_judge_thread_works_under_the_limit_of_the_request(monkeypatch):
    seen = []
    monkeypatch.setattr(vision, "ocr_words", lambda *a: ocr("A", size=(80, 60)))
    monkeypatch.setattr(judge, "judge_output", lambda *a: seen.append(deadline.remaining(600.0)) or {"status": "unavailable"})
    image = picture()
    with deadline.until(time.monotonic() + 30):
        jobs.check_output(
            jobs.SourceOcr(image), image, image.data, (80, 60), "en", {"judge": True, "verify_details": False, "ocr": False}
        )
    assert len(seen) == 1 and seen[0] <= 30


def test_vision_gets_the_time_that_is_left_for_the_call_and_for_its_retries(monkeypatch):
    seen = {}

    class Client:
        def document_text_detection(self, **kwargs):
            seen.update(kwargs)
            raise RuntimeError("stop here")

    monkeypatch.setattr(vision, "_client", Client)
    with deadline.until(time.monotonic() + 30), pytest.raises(RuntimeError):
        vision._annotate(b"x")
    assert seen["timeout"] <= 30 and seen["retry"].timeout == seen["timeout"]


@pytest.mark.parametrize(
    ("timeout_s", "v1_deadline_s", "starts_until", "stops_at"),
    [("240", "210", 210, 230), ("", "210", 210, 230), ("120", "210", 110, 110), ("300", "210", 210, 290)],
)
def test_the_wait_of_the_caller_sets_the_limits(monkeypatch, tmp_path, timeout_s, v1_deadline_s, starts_until, stops_at):
    monkeypatch.setenv("LAB_DATA_DIR", str(tmp_path))
    monkeypatch.setenv("SERVICE_TOKEN", "service-secret-token")
    monkeypatch.setenv("V1_DEADLINE_S", v1_deadline_s)
    seen = []

    def run(image, lang, name, rid, start_until, **kwargs):
        seen.append((start_until - time.monotonic(), deadline.remaining(1e6)))
        return policy.Outcome("error", "deadline")

    monkeypatch.setattr(policy, "run", run)
    client = TestClient(create_app())
    files = {"image": ("a.png", png_of_size((80, 60)), "image/png")}
    data = {"target_lang": "en", "timeout_s": timeout_s}
    assert client.post("/v1/translations", headers=HEADERS, files=files, data=data).status_code == 200
    assert seen[0] == (pytest.approx(starts_until, abs=3), pytest.approx(stops_at, abs=3))


@pytest.mark.parametrize("bad", ["soon", "0", "-5", "nan", "inf"])
def test_a_bad_timeout_is_a_400(monkeypatch, tmp_path, bad):
    monkeypatch.setenv("LAB_DATA_DIR", str(tmp_path))
    monkeypatch.setenv("SERVICE_TOKEN", "service-secret-token")
    answer = TestClient(create_app()).post(
        "/v1/translations", headers=HEADERS, files={"image": ("a.png", png_of_size((80, 60)), "image/png")},
        data={"target_lang": "en", "timeout_s": bad},
    )  # fmt: skip
    assert answer.status_code == 400 and answer.json()["reason"] == "bad_request"
