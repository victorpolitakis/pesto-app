"""FastAPI app: GET /health, POST /v1/pair, POST /v1/assistant and /v1/dictate."""

import asyncio
import contextlib
import json
import secrets
import time
from collections.abc import Callable
from contextlib import asynccontextmanager

from fastapi import (
    Depends,
    FastAPI,
    HTTPException,
    Request,
    WebSocket,
    WebSocketDisconnect,
)
from fastapi.responses import JSONResponse, Response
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
    Error,
    PairRequest,
    PairResponse,
    Start,
    assistant_request,
    client_message,
)
from .session import DictationSession, InboxItem, SessionLimits
from .stt import SonioxClient, SttConfig, SttFactory

# Close codes: 1008 policy violation (token), 1003 unsupported data.
_CLOSE_POLICY = 1008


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


def token_ok(conn: HTTPConnection, app_token: str, devices: DeviceRegistry) -> bool:
    """The token of a paired device (Δ24), or PESTO_APP_TOKEN for the Mac's tools."""
    header = conn.headers.get("authorization", "")
    given = header.removeprefix("Bearer ").strip() or conn.query_params.get("token", "")
    if not given:
        return False
    if app_token and secrets.compare_digest(given.encode(), app_token.encode()):
        return True
    return devices.is_valid(given)


def create_app(
    settings: Settings | None = None,
    *,
    stt_factory: SttFactory | None = None,
    provider: LlmProvider | None = None,
    limits: SessionLimits | None = None,
    devices: DeviceRegistry | None = None,
    assistant_clock: Callable[[], float] | None = None,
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

    def require_assistant_device(http_request: Request) -> str:
        header = http_request.headers.get("authorization", "")
        if not header.startswith("Bearer "):
            raise HTTPException(status_code=403, detail="unauthorized")
        given = header.removeprefix("Bearer ").strip()
        if not given:
            raise HTTPException(status_code=403, detail="unauthorized")
        if settings.pesto_app_token and secrets.compare_digest(
            given.encode(), settings.pesto_app_token.encode()
        ):
            return "app_token"
        device = devices.authenticate(given)
        if device is None:
            raise HTTPException(status_code=403, detail="unauthorized")
        return f"device:{device.token_sha256[:16]}"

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

    @app.get("/health")
    async def health() -> dict:
        return {"status": "ok"}

    @app.post("/v1/pair")
    async def pair(request: PairRequest) -> PairResponse:
        # No token here, that is the point; without an active code it is always
        # wrong (docs/protocol.md). async on purpose: the file is read and written
        # without a pause in the event loop, so parallel attempts share no count.
        token = devices.pair(request.code, request.device_name)
        if token is None:
            raise HTTPException(status_code=403, detail="wrong code")
        return PairResponse(token=token)

    @app.post("/v1/assistant")
    async def assistant_turn(
        http_request: Request,
        device_key: str = Depends(require_assistant_device),
    ) -> Response:
        max_bytes = settings.assistant_max_body_bytes
        cl_header = http_request.headers.get("content-length")
        if cl_header is not None:
            try:
                content_length = int(cl_header)
            except ValueError:
                return JSONResponse(
                    status_code=400, content={"detail": "invalid_content_length"}
                )
            if content_length < 0:
                return JSONResponse(
                    status_code=400, content={"detail": "invalid_content_length"}
                )
            if content_length > max_bytes:
                return JSONResponse(
                    status_code=413, content={"detail": "body_too_large"}
                )
        chunks: list[bytes] = []
        total = 0
        async for chunk in http_request.stream():
            total += len(chunk)
            if total > max_bytes:
                return JSONResponse(
                    status_code=413, content={"detail": "body_too_large"}
                )
            chunks.append(chunk)
        try:
            body_text = b"".join(chunks).decode("utf-8")
        except UnicodeDecodeError:
            return JSONResponse(status_code=422, content={"detail": "invalid_utf8"})
        try:
            parsed = assistant_request.validate_json(body_text)
        except ValidationError as e:
            return JSONResponse(
                status_code=422,
                content={
                    "detail": json.loads(e.json(include_url=False, include_input=False))
                },
            )
        try:
            response = await assistant.handle(parsed, device_key=device_key)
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
        return JSONResponse(content=response.model_dump())

    # TODO(X13): POST /v1/rewrite for a playground on the phone: one profile at a
    # time, the same TextPipeline, no metrics and no History.

    @app.websocket("/v1/dictate")
    async def dictate(websocket: WebSocket) -> None:
        if not token_ok(websocket, settings.pesto_app_token, devices):
            await websocket.close(code=_CLOSE_POLICY)
            return
        await websocket.accept()

        async def emit(message: BaseModel) -> None:
            await _send(websocket, message)

        async def reject(code: str, message: str) -> None:
            await emit(Error(code=code, message=message, retryable=False))
            await websocket.close()

        try:
            start = client_message.validate_json(await websocket.receive_text())
        except (ValidationError, KeyError) as e:
            await reject("bad_request", str(e))
            return
        except WebSocketDisconnect:
            return
        if not isinstance(start, Start):
            await reject("bad_request", "the first message must be start")
            return
        if not pipeline.has_profile(start.profile):
            await reject("unknown_profile", f"no profile named {start.profile!r}")
            return

        inbox: asyncio.Queue[InboxItem] = asyncio.Queue()
        session = DictationSession(
            start,
            stt_factory=stt_factory,
            pipeline=pipeline,
            emit=emit,
            limits=limits,
            metrics_path=settings.metrics_path,
        )
        task = asyncio.get_running_loop().create_task(session.run(inbox))
        receiver = asyncio.get_running_loop().create_task(
            _receive(websocket, inbox, emit)
        )
        await asyncio.wait([task, receiver], return_when=asyncio.FIRST_COMPLETED)
        if not task.done():
            await task  # the client left: the session sees None and stops
        receiver.cancel()
        with contextlib.suppress(asyncio.CancelledError, WebSocketDisconnect):
            await receiver
        with contextlib.suppress(RuntimeError):
            await websocket.close()

    return app


async def _send(websocket: WebSocket, message: BaseModel) -> None:
    # A client that left must not stop the session before its cleanup.
    with contextlib.suppress(WebSocketDisconnect, RuntimeError):
        await websocket.send_text(message.model_dump_json())


async def _receive(websocket: WebSocket, inbox: asyncio.Queue, emit) -> None:
    try:
        while True:
            message = await websocket.receive()
            if message["type"] == "websocket.disconnect":
                break
            if message.get("bytes") is not None:
                inbox.put_nowait(message["bytes"])
            elif message.get("text") is not None:
                try:
                    item = client_message.validate_json(message["text"])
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
                inbox.put_nowait(item)
    finally:
        inbox.put_nowait(None)
