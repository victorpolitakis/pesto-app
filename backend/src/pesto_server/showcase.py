"""Rate limiting and usage quotas for showcase enrolment and demo sessions."""

import math
import time
from collections import OrderedDict, deque
from collections.abc import Callable


class SlidingWindowLimiter:
    """Sliding-window rate limiter with per-minute and per-hour caps."""

    def __init__(
        self,
        *,
        rpm: int,
        rph: int,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._windows: tuple[tuple[float, int], ...] = (
            (60.0, rpm),
            (3600.0, rph),
        )
        self._clock = clock
        self._events: deque[float] = deque()

    def check_and_record(self) -> int | None:
        """Record an event if allowed, else return retry_after_s (>= 1)."""
        now = self._clock()
        while self._events and now - self._events[0] >= 3600.0:
            self._events.popleft()

        retry_after = 0
        for window_s, limit in self._windows:
            if limit <= 0:
                retry_after = max(retry_after, int(window_s))
                continue
            cutoff = now - window_s
            in_window = [ts for ts in self._events if ts > cutoff]
            if len(in_window) >= limit:
                wait_s = max(1, math.ceil(window_s - (now - in_window[0])))
                retry_after = max(retry_after, wait_s)
        if retry_after > 0:
            return retry_after
        self._events.append(now)
        return None


class KeyedSlidingWindowLimiter:
    """Per-client sliding-window limiter with a higher global ceiling."""

    def __init__(
        self,
        *,
        rpm: int,
        rph: int,
        global_rpm: int | None = None,
        global_rph: int | None = None,
        max_keys: int = 512,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._rpm = rpm
        self._rph = rph
        self._max_keys = max_keys
        self._clock = clock
        self._per_key: OrderedDict[str, SlidingWindowLimiter] = OrderedDict()
        self._global = SlidingWindowLimiter(
            rpm=global_rpm if global_rpm is not None else max(rpm * 5, 100),
            rph=global_rph if global_rph is not None else max(rph * 5, 300),
            clock=clock,
        )

    def check_and_record(self, key: str) -> int | None:
        bucket = self._per_key.get(key)
        if bucket is None:
            if len(self._per_key) >= self._max_keys:
                self._per_key.popitem(last=False)
            bucket = SlidingWindowLimiter(
                rpm=self._rpm, rph=self._rph, clock=self._clock
            )
            self._per_key[key] = bucket
        else:
            self._per_key.move_to_end(key)

        retry_key = bucket.check_and_record()
        if retry_key is not None:
            return retry_key
        return self._global.check_and_record()


class ShowcaseUsageLimiter:
    """In-memory concurrency and cumulative quota tracker for showcase usage."""

    def __init__(
        self,
        *,
        max_concurrent: int = 3,
        max_per_device: int = 1,
        max_sessions: int = 60,
        max_audio_s: float = 1800.0,
        max_assistant_calls: int = 100,
    ) -> None:
        self.max_concurrent = max_concurrent
        self.max_per_device = max_per_device
        self.max_sessions = max_sessions
        self.max_audio_s = max_audio_s
        self.max_assistant_calls = max_assistant_calls

        self.active_global = 0
        self._active_per_device: dict[str, int] = {}
        self.total_sessions = 0
        self.total_audio_s = 0.0
        self.assistant_calls = 0

    def try_start_dictation(self, device_key: str) -> str | None:
        """Reserve a dictation slot. Returns None, 'quota_exceeded', or 'busy'."""
        if (
            self.total_sessions >= self.max_sessions
            or self.total_audio_s >= self.max_audio_s
        ):
            return "quota_exceeded"
        if (
            self.active_global >= self.max_concurrent
            or self._active_per_device.get(device_key, 0) >= self.max_per_device
        ):
            return "busy"
        self.active_global += 1
        self._active_per_device[device_key] = (
            self._active_per_device.get(device_key, 0) + 1
        )
        self.total_sessions += 1
        return None

    def finish_dictation(self, device_key: str, audio_s: float) -> None:
        """Release a dictation slot and charge recorded audio duration."""
        self.active_global = max(0, self.active_global - 1)
        remaining = self._active_per_device.get(device_key, 0) - 1
        if remaining <= 0:
            self._active_per_device.pop(device_key, None)
        else:
            self._active_per_device[device_key] = remaining
        self.total_audio_s += max(0.0, audio_s)

    def has_assistant_budget(self) -> bool:
        """True if another showcase assistant LLM call is within budget."""
        return self.assistant_calls < self.max_assistant_calls

    def record_assistant_call(self) -> None:
        """Record one completed showcase assistant LLM call."""
        self.assistant_calls += 1

    def try_consume_assistant(self) -> bool:
        """Consume one showcase assistant call if under the cumulative cap."""
        if not self.has_assistant_budget():
            return False
        self.record_assistant_call()
        return True
