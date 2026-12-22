"""When the current request must stop, for every wait and external call it makes.

`until(stop_at)` sets the limit for the code inside it (a context variable: work handed to another thread needs
`contextvars.copy_context().run`). The lab sets no limit, and then nothing here changes a timeout or a wait.
Closing a call only ends the work on this side: the provider may still finish and bill what it had started.
"""

from __future__ import annotations

import threading
import time
from contextlib import contextmanager
from contextvars import ContextVar

from .models import ModeError

_stop_at: ContextVar[float | None] = ContextVar("stop_at", default=None)


class DeadlineExceeded(ModeError):
    """The request has no time left for the next step."""

    def __init__(self) -> None:
        super().__init__("the time limit of the request is reached")


@contextmanager
def until(stop_at: float):
    """`stop_at` is an absolute `time.monotonic()` value."""
    token = _stop_at.set(stop_at)
    try:
        yield
    finally:
        _stop_at.reset(token)


def remaining(cap: float) -> float:
    """The seconds the next call may take: `cap`, or what is left when that is less."""
    stop_at = _stop_at.get()
    if stop_at is None:
        return cap
    left = stop_at - time.monotonic()
    if left <= 0:
        raise DeadlineExceeded
    return min(cap, left)


def sleep(seconds: float) -> None:
    """`time.sleep`, or DeadlineExceeded at once when the wait would use up the time that is left."""
    if remaining(seconds + 1.0) <= seconds:
        raise DeadlineExceeded
    time.sleep(seconds)


@contextmanager
def slot(semaphore: threading.Semaphore):
    """One slot of `semaphore`, waiting for it no longer than the request may live."""
    if not semaphore.acquire(timeout=remaining(threading.TIMEOUT_MAX)):
        raise DeadlineExceeded
    try:
        yield
    finally:
        semaphore.release()
