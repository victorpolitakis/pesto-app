"""FastAPI app: /health, /v1/auth, /v1/pair, /v1/assistant, /v1/dictate and showcase."""

import asyncio
import contextlib
import hashlib
import json
import secrets
import time
from collections.abc import Callable
from contextlib import asynccontextmanager
from dataclasses import dataclass, replace
from pathlib import Path
from typing import Annotated

from fastapi import (
    Depends,
    FastAPI,
    HTTPException,
    Request,
    WebSocket,
    WebSocketDisconnect,
)
from fastapi.responses import HTMLResponse, JSONResponse, Response, StreamingResponse
from pydantic import BaseModel, ValidationError
from starlette.requests import HTTPConnection

from .assistant import (
    AssistantBusyError,
    AssistantService,
    InvalidPlanError,
    RateLimitExceeded,
    UnexpectedToolResultsError,
)
from .config import Settings
from .devices import DeviceRegistry
from .llm.claude_cli import ClaudeCodeCli, LlmProvider
from .llm.profiles import load_profiles
from .pipeline import TextPipeline
from .protocol import (
    BYTES_PER_SECOND,
    Error,
    PairRequest,
    PairResponse,
    Start,
    assistant_request,
    client_message,
)
from .session import DictationSession, InboxItem, SessionLimits
from .showcase import KeyedSlidingWindowLimiter, ShowcaseUsageLimiter
from .stt import SonioxClient, SttConfig, SttFactory

# Close codes: 1008 policy violation (token), 1003 unsupported data.
_CLOSE_POLICY = 1008
_APK_CHUNK_BYTES = 65_536
_APK_STREAM_TIMEOUT_S = 300.0
_DICTATE_INBOX_MAXSIZE = 64
_INSTALL_PAGE_HEADERS = {
    "Content-Security-Policy": (
        "default-src 'none'; style-src 'unsafe-inline'; img-src data:;"
    ),
    "X-Content-Type-Options": "nosniff",
    "X-Frame-Options": "DENY",
    "Referrer-Policy": "no-referrer",
    "Cache-Control": "no-store",
}


@dataclass(frozen=True)
class AuthInfo:
    device_key: str
    is_showcase: bool
    expires_at: float | None = None


def soniox_factory(settings: Settings) -> SttFactory:
    async def connect(config: SttConfig):
        return await SonioxClient.connect(
            settings.soniox_url, settings.soniox_api_key, settings.soniox_model, config
        )

    return connect


def default_provider(settings: Settings) -> LlmProvider:
    return ClaudeCodeCli(
        settings.claude_cmd,
        settings.llm_model,
        effort=settings.llm_effort,
        timeout_s=settings.llm_timeout_s,
        idle_s=settings.llm_warm_idle_s,
    )


def authenticate_connection(
    conn: HTTPConnection,
    app_token: str,
    devices: DeviceRegistry,
    *,
    allow_query: bool,
) -> AuthInfo | None:
    """Authenticate Bearer header (or ?token= if allow_query)."""
    header = conn.headers.get("authorization", "")
    given = ""
    if header.startswith("Bearer "):
        given = header.removeprefix("Bearer ").strip()
    if not given and allow_query:
        given = conn.query_params.get("token", "").strip()
    if not given:
        return None
    if app_token and secrets.compare_digest(given.encode(), app_token.encode()):
        return AuthInfo("app_token", False, None)
    device = devices.authenticate(given)
    if device is None:
        return None
    key = hashlib.sha256(device.name.encode()).hexdigest()[:16]
    return AuthInfo(f"device:{key}", device.showcase, device.expires_at)


def token_ok(conn: HTTPConnection, app_token: str, devices: DeviceRegistry) -> bool:
    """The token of a paired device (Δ24), or PESTO_APP_TOKEN for the Mac's tools."""
    return (
        authenticate_connection(conn, app_token, devices, allow_query=True) is not None
    )


def _client_ip(http_request: Request, *, trust_proxy: bool) -> str:
    host = http_request.client.host if http_request.client else "unknown"
    if trust_proxy and host in ("127.0.0.1", "::1"):
        cf_ip = (http_request.headers.get("cf-connecting-ip") or "").strip()
        if cf_ip:
            return cf_ip
        xff = http_request.headers.get("x-forwarded-for") or ""
        if xff:
            parts = [p.strip() for p in xff.split(",") if p.strip()]
            if parts:
                return parts[-1]
    return host


async def _read_bounded_body(
    http_request: Request, max_bytes: int
) -> tuple[str | None, JSONResponse | None]:
    cl_header = http_request.headers.get("content-length")
    if cl_header is not None:
        try:
            content_length = int(cl_header)
        except ValueError:
            return None, JSONResponse(
                status_code=400, content={"detail": "invalid_content_length"}
            )
        if content_length < 0:
            return None, JSONResponse(
                status_code=400, content={"detail": "invalid_content_length"}
            )
        if content_length > max_bytes:
            return None, JSONResponse(
                status_code=413, content={"detail": "body_too_large"}
            )
    chunks: list[bytes] = []
    total = 0
    async for chunk in http_request.stream():
        total += len(chunk)
        if total > max_bytes:
            return None, JSONResponse(
                status_code=413, content={"detail": "body_too_large"}
            )
        chunks.append(chunk)
    try:
        return b"".join(chunks).decode("utf-8"), None
    except UnicodeDecodeError:
        return None, JSONResponse(status_code=422, content={"detail": "invalid_utf8"})


def _apk_headers(size: int) -> dict[str, str]:
    return {
        "Content-Length": str(size),
        "Content-Disposition": 'attachment; filename="pesto-showcase.apk"',
        "X-Content-Type-Options": "nosniff",
        "Cache-Control": "no-store",
    }


def create_app(
    settings: Settings | None = None,
    *,
    stt_factory: SttFactory | None = None,
    provider: LlmProvider | None = None,
    limits: SessionLimits | None = None,
    devices: DeviceRegistry | None = None,
    assistant_clock: Callable[[], float] | None = None,
    pair_clock: Callable[[], float] | None = None,
) -> FastAPI:
    settings = settings or Settings()
    stt_factory = stt_factory or soniox_factory(settings)
    provider = provider or default_provider(settings)
    limits = limits or SessionLimits.from_settings(settings)
    devices = devices or DeviceRegistry(settings.devices_path)
    pipeline = TextPipeline(load_profiles(settings.profiles_dir), provider)
    assistant = AssistantService(
        provider,
        rpm=settings.assistant_rpm,
        rph=settings.assistant_rph,
        rpd=settings.assistant_rpd,
        max_concurrency=settings.assistant_max_concurrency,
        queue_timeout_s=settings.assistant_queue_timeout_s,
        metrics_path=settings.metrics_path,
        clock=assistant_clock or time.monotonic,
    )
    pair_limiter = KeyedSlidingWindowLimiter(
        rpm=settings.pair_rpm,
        rph=settings.pair_rph,
        clock=pair_clock or time.monotonic,
    )
    usage_limiter = ShowcaseUsageLimiter(
        max_concurrent=settings.showcase_max_concurrent_sessions,
        max_per_device=settings.showcase_max_device_concurrent_sessions,
        max_sessions=settings.showcase_max_sessions,
        max_audio_s=settings.showcase_max_audio_s,
        max_assistant_calls=settings.showcase_max_assistant_calls,
    )

    def require_device(http_request: Request) -> AuthInfo:
        auth = authenticate_connection(
            http_request, settings.pesto_app_token, devices, allow_query=False
        )
        if auth is None:
            raise HTTPException(status_code=403, detail="unauthorized")
        return auth

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        yield
        await provider.aclose()

    # No /docs, /redoc or /openapi.json (Δ16): nothing about the API without a token.
    app = FastAPI(
        title="pesto-server",
        lifespan=lifespan,
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )
    app.state.pipeline = pipeline
    app.state.assistant = assistant
    app.state.pair_limiter = pair_limiter
    app.state.usage_limiter = usage_limiter

    @app.get("/health")
    async def health() -> dict:
        return {"status": "ok"}

    @app.get("/v1/auth")
    async def auth_check(
        _auth: Annotated[AuthInfo, Depends(require_device)],
    ) -> dict:
        return {"status": "ok"}

    @app.post("/v1/pair")
    async def pair(http_request: Request) -> Response:
        # No token here, that is the point; without an active code or showcase
        # secret it is always rejected. async on purpose: the file is read and
        # written without a pause in the event loop, so parallel attempts share
        # no count.
        body_text, err = await _read_bounded_body(
            http_request, settings.pair_max_body_bytes
        )
        if err is not None:
            return err
        client_key = _client_ip(http_request, trust_proxy=settings.showcase_mode)
        retry_after = pair_limiter.check_and_record(client_key)
        if retry_after is not None:
            return JSONResponse(
                status_code=429,
                content={"detail": "rate_limited", "retry_after_s": retry_after},
                headers={"Retry-After": str(retry_after)},
            )
        try:
            parsed = PairRequest.model_validate_json(body_text or "")
        except ValidationError as e:
            return JSONResponse(
                status_code=422,
                content={
                    "detail": json.loads(e.json(include_url=False, include_input=False))
                },
            )
        if parsed.code is not None:
            token = devices.pair(parsed.code, parsed.device_name)
            if token is None:
                raise HTTPException(status_code=403, detail="wrong code")
            return JSONResponse(content=PairResponse(token=token).model_dump())

        token, reason = devices.enrol_showcase(
            parsed.enrol_secret or "", parsed.device_name, parsed.install_id
        )
        if reason == "ok" and token:
            return JSONResponse(content=PairResponse(token=token).model_dump())
        if reason == "cap_reached":
            raise HTTPException(status_code=403, detail="showcase_full")
        raise HTTPException(status_code=403, detail="unauthorized")

    @app.post("/v1/assistant")
    async def assistant_turn(
        http_request: Request,
        auth: Annotated[AuthInfo, Depends(require_device)],
    ) -> Response:
        apply_showcase = settings.showcase_mode or auth.is_showcase
        body_text, err = await _read_bounded_body(
            http_request, settings.assistant_max_body_bytes
        )
        if err is not None:
            return err
        try:
            parsed = assistant_request.validate_json(body_text or "")
        except ValidationError as e:
            return JSONResponse(
                status_code=422,
                content={
                    "detail": json.loads(e.json(include_url=False, include_input=False))
                },
            )
        if apply_showcase and not usage_limiter.has_assistant_budget():
            return JSONResponse(
                status_code=429,
                content={"detail": "rate_limited", "retry_after_s": 3600},
                headers={"Retry-After": "3600"},
            )
        try:
            response = await assistant.handle(parsed, device_key=auth.device_key)
        except InvalidPlanError:
            return JSONResponse(
                status_code=409, content={"detail": "invalid_or_expired_plan"}
            )
        except UnexpectedToolResultsError:
            return JSONResponse(
                status_code=422, content={"detail": "unexpected_tool_results"}
            )
        except RateLimitExceeded as e:
            return JSONResponse(
                status_code=429,
                content={"detail": "rate_limited", "retry_after_s": e.retry_after_s},
                headers={"Retry-After": str(e.retry_after_s)},
            )
        except AssistantBusyError as e:
            return JSONResponse(
                status_code=503,
                content={"detail": "busy", "retry_after_s": e.retry_after_s},
                headers={"Retry-After": str(e.retry_after_s)},
            )
        if (
            apply_showcase
            and getattr(response, "fallback_reason", None) != "guard:input"
        ):
            usage_limiter.record_assistant_call()
        return JSONResponse(content=response.model_dump())

    # TODO(X13): POST /v1/rewrite for a playground on the phone: one profile at a
    # time, the same TextPipeline, no metrics and no History.

    @app.websocket("/v1/dictate")
    async def dictate(websocket: WebSocket) -> None:
        auth = authenticate_connection(
            websocket, settings.pesto_app_token, devices, allow_query=True
        )
        if auth is None:
            await websocket.close(code=_CLOSE_POLICY)
            return
        apply_showcase_limits = settings.showcase_mode or auth.is_showcase

        await websocket.accept()

        async def emit(message: BaseModel) -> None:
            await _send(websocket, message)

        async def reject(code: str, message: str, *, retryable: bool = False) -> None:
            await emit(Error(code=code, message=message, retryable=retryable))
            await websocket.close()

        tracked = False
        if apply_showcase_limits:
            limit_err = usage_limiter.try_start_dictation(auth.device_key)
            if limit_err == "busy":
                await reject("busy", "server busy", retryable=True)
                return
            if limit_err == "quota_exceeded":
                await reject(
                    "quota_exceeded", "showcase quota reached", retryable=False
                )
                return
            tracked = True

        session: DictationSession | None = None
        try:
            try:
                raw_start = await asyncio.wait_for(
                    websocket.receive_text(), timeout=settings.dictate_start_timeout_s
                )
            except TimeoutError:
                await reject("bad_request", "start timeout")
                return
            except KeyError as e:
                await reject("bad_request", str(e))
                return
            except WebSocketDisconnect:
                return

            if len(raw_start.encode("utf-8")) > settings.dictate_max_text_bytes:
                await reject("bad_request", "frame too large")
                return

            try:
                start = client_message.validate_json(raw_start)
            except (ValidationError, KeyError) as e:
                await reject("bad_request", str(e))
                return
            if not isinstance(start, Start):
                await reject("bad_request", "the first message must be start")
                return
            if not pipeline.has_profile(start.profile):
                await reject("unknown_profile", f"no profile named {start.profile!r}")
                return

            session_limits = limits
            if apply_showcase_limits:
                max_wall = settings.showcase_session_max_wall_s
                if auth.expires_at is not None:
                    max_wall = min(max_wall, max(0.0, auth.expires_at - devices.now()))
                if limits.max_wall_s is not None:
                    max_wall = min(max_wall, limits.max_wall_s)
                session_limits = replace(
                    limits,
                    max_audio_s=min(
                        limits.max_audio_s, settings.showcase_session_max_audio_s
                    ),
                    max_wall_s=max_wall,
                )

            inbox: asyncio.Queue[InboxItem] = asyncio.Queue(
                maxsize=_DICTATE_INBOX_MAXSIZE
            )
            session = DictationSession(
                start,
                stt_factory=stt_factory,
                pipeline=pipeline,
                emit=emit,
                limits=session_limits,
                metrics_path=settings.metrics_path,
            )
            task = asyncio.get_running_loop().create_task(session.run(inbox))
            receiver = asyncio.get_running_loop().create_task(
                _receive(
                    websocket,
                    inbox,
                    emit,
                    max_text_bytes=settings.dictate_max_text_bytes,
                    max_binary_bytes=settings.dictate_max_binary_bytes,
                )
            )
            await asyncio.wait([task, receiver], return_when=asyncio.FIRST_COMPLETED)
            if not task.done():
                await task  # the client left: the session sees None and stops
            receiver.cancel()
            with contextlib.suppress(asyncio.CancelledError, WebSocketDisconnect):
                await receiver
            with contextlib.suppress(RuntimeError, WebSocketDisconnect):
                await websocket.close()
        finally:
            if tracked:
                recorded_bytes = session.audio_bytes if session is not None else 0
                usage_limiter.finish_dictation(
                    auth.device_key, recorded_bytes / BYTES_PER_SECOND
                )

    if settings.showcase_apk_path is not None:
        apk_sem = asyncio.Semaphore(settings.showcase_max_apk_downloads_concurrent)
        apk_cache: dict[str, tuple[Path, int, int, str]] = {}

        def _resolve_apk() -> Path | None:
            if not devices.is_showcase_active():
                return None
            apk_path = settings.showcase_apk_path
            if apk_path is None:
                return None
            try:
                resolved = apk_path.resolve(strict=True)
            except OSError:
                return None
            if not resolved.is_file():
                return None
            return resolved

        def _apk_metadata(path: Path) -> tuple[int, str]:
            st = path.stat()
            cached = apk_cache.get("apk")
            if (
                cached is not None
                and cached[0] == path
                and cached[1] == st.st_mtime_ns
                and cached[2] == st.st_size
            ):
                return cached[2], cached[3]
            digest = hashlib.sha256()
            with path.open("rb") as fh:
                for chunk in iter(lambda: fh.read(_APK_CHUNK_BYTES), b""):
                    digest.update(chunk)
            hex_digest = digest.hexdigest()
            apk_cache["apk"] = (path, st.st_mtime_ns, st.st_size, hex_digest)
            return st.st_size, hex_digest

        @app.get("/")
        async def showcase_install_page() -> Response:
            apk = _resolve_apk()
            if apk is None:
                raise HTTPException(status_code=404, detail="not found")
            try:
                size, digest = await asyncio.to_thread(_apk_metadata, apk)
            except OSError:
                raise HTTPException(status_code=404, detail="not found") from None
            from .showcase_page import render_install_page

            return HTMLResponse(
                render_install_page(size, digest),
                headers=_INSTALL_PAGE_HEADERS,
            )

        @app.head("/pesto.apk")
        async def showcase_apk_head() -> Response:
            apk = _resolve_apk()
            if apk is None:
                raise HTTPException(status_code=404, detail="not found")
            try:
                size = apk.stat().st_size
            except OSError:
                raise HTTPException(status_code=404, detail="not found") from None
            return Response(
                status_code=200,
                media_type="application/vnd.android.package-archive",
                headers=_apk_headers(size),
            )

        @app.get("/pesto.apk")
        async def showcase_apk_download() -> Response:
            apk = _resolve_apk()
            if apk is None:
                raise HTTPException(status_code=404, detail="not found")
            try:
                await asyncio.wait_for(apk_sem.acquire(), timeout=2.0)
            except TimeoutError:
                return JSONResponse(status_code=503, content={"detail": "busy"})
            try:
                size = apk.stat().st_size
                fh = apk.open("rb")
            except OSError:
                apk_sem.release()
                raise HTTPException(status_code=404, detail="not found") from None

            async def _stream():
                try:
                    async with asyncio.timeout(_APK_STREAM_TIMEOUT_S):
                        while True:
                            chunk = await asyncio.to_thread(fh.read, _APK_CHUNK_BYTES)
                            if not chunk:
                                break
                            yield chunk
                finally:
                    fh.close()
                    apk_sem.release()

            return StreamingResponse(
                _stream(),
                media_type="application/vnd.android.package-archive",
                headers=_apk_headers(size),
            )

    return app


async def _send(websocket: WebSocket, message: BaseModel) -> None:
    # A client that left must not stop the session before its cleanup.
    with contextlib.suppress(WebSocketDisconnect, RuntimeError):
        await websocket.send_text(message.model_dump_json())


async def _receive(
    websocket: WebSocket,
    inbox: asyncio.Queue,
    emit,
    *,
    max_text_bytes: int = 32_768,
    max_binary_bytes: int = 65_536,
) -> None:
    try:
        while True:
            message = await websocket.receive()
            if message["type"] == "websocket.disconnect":
                break
            if message.get("bytes") is not None:
                data: bytes = message["bytes"]
                if len(data) > max_binary_bytes:
                    await emit(
                        Error(
                            code="bad_request",
                            message="frame too large",
                            retryable=False,
                        )
                    )
                    break
                try:
                    inbox.put_nowait(data)
                except asyncio.QueueFull:
                    await emit(
                        Error(
                            code="bad_request",
                            message="too fast",
                            retryable=False,
                        )
                    )
                    break
            elif message.get("text") is not None:
                text: str = message["text"]
                if len(text.encode("utf-8")) > max_text_bytes:
                    await emit(
                        Error(
                            code="bad_request",
                            message="frame too large",
                            retryable=False,
                        )
                    )
                    break
                try:
                    item = client_message.validate_json(text)
                except ValidationError as e:
                    await emit(
                        Error(code="bad_request", message=str(e), retryable=False)
                    )
                    continue
                if isinstance(item, Start):
                    await emit(
                        Error(
                            code="bad_request",
                            message="already started",
                            retryable=False,
                        )
                    )
                    continue
                try:
                    inbox.put_nowait(item)
                except asyncio.QueueFull:
                    await emit(
                        Error(
                            code="bad_request",
                            message="too fast",
                            retryable=False,
                        )
                    )
                    break
    finally:
        try:
            inbox.put_nowait(None)
        except asyncio.QueueFull:
            with contextlib.suppress(asyncio.QueueEmpty):
                inbox.get_nowait()
            with contextlib.suppress(asyncio.QueueFull):
                inbox.put_nowait(None)
