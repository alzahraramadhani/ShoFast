"""Server-Sent Events (SSE) realtime event bus and header-only authenticated stream."""

from __future__ import annotations

import asyncio
import json
import uuid
from collections import defaultdict, deque
from collections.abc import AsyncIterator
from dataclasses import dataclass
from typing import Annotated, Any

from fastapi import APIRouter, Header, Request
from fastapi.responses import StreamingResponse

from app.db.session import get_session_factory
from app.middleware.auth import authenticate_bearer_token

router = APIRouter(prefix="/api/v1/events", tags=["Events"])

KEEPALIVE_INTERVAL_SECONDS = 25.0
RETRY_MS = 3000
MAX_HISTORY_PER_OWNER = 200
MAX_SUBSCRIBER_QUEUE_SIZE = 100


@dataclass(frozen=True, slots=True)
class SseEvent:
    """Immutable SSE event frame stored in history and pushed to subscribers."""

    event_id: str
    event_name: str
    data: dict[str, Any]

    def format_frame(self) -> str:
        """Render standard single-line JSON SSE frame per Docs/04 section 3.6."""
        payload = json.dumps(self.data, separators=(",", ":"), ensure_ascii=False)
        return f"id: {self.event_id}\nevent: {self.event_name}\ndata: {payload}\n\n"


class SseEventBus:
    """Owner-scoped in-process async pub/sub event bus with Last-Event-ID replay."""

    def __init__(
        self,
        *,
        max_history: int = MAX_HISTORY_PER_OWNER,
        max_queue_size: int = MAX_SUBSCRIBER_QUEUE_SIZE,
    ) -> None:
        self._max_history = max_history
        self._max_queue_size = max_queue_size
        self._history: dict[uuid.UUID, deque[SseEvent]] = defaultdict(
            lambda: deque(maxlen=self._max_history)
        )
        self._subscribers: dict[uuid.UUID, set[asyncio.Queue[SseEvent]]] = defaultdict(set)

    def publish(
        self,
        owner_id: uuid.UUID,
        event_name: str,
        data: dict[str, Any],
    ) -> SseEvent:
        """Publish an event to all active subscribers for owner_id."""
        event = SseEvent(
            event_id=str(uuid.uuid4()),
            event_name=event_name,
            data=data,
        )
        self._history[owner_id].append(event)
        for queue in list(self._subscribers.get(owner_id, ())):
            if queue.full():
                try:
                    queue.get_nowait()
                except asyncio.QueueEmpty:
                    pass
            try:
                queue.put_nowait(event)
            except asyncio.QueueFull:
                pass
        return event

    def replay_since(self, owner_id: uuid.UUID, last_event_id: str | None) -> list[SseEvent]:
        """Return buffered events strictly after last_event_id if found in owner history."""
        if not last_event_id:
            return []
        history = list(self._history.get(owner_id, ()))
        for idx, evt in enumerate(history):
            if evt.event_id == last_event_id:
                return history[idx + 1 :]
        return []

    def subscribe(self, owner_id: uuid.UUID) -> asyncio.Queue[SseEvent]:
        """Register a new subscriber queue for owner_id."""
        queue: asyncio.Queue[SseEvent] = asyncio.Queue(maxsize=self._max_queue_size)
        self._subscribers[owner_id].add(queue)
        return queue

    def unsubscribe(self, owner_id: uuid.UUID, queue: asyncio.Queue[SseEvent]) -> None:
        """Remove subscriber queue cleanly when client disconnects."""
        subs = self._subscribers.get(owner_id)
        if subs is not None:
            subs.discard(queue)
            if not subs:
                self._subscribers.pop(owner_id, None)

    def clear(self) -> None:
        """Reset all buffered events and subscribers (for test isolation)."""
        self._history.clear()
        self._subscribers.clear()


event_bus = SseEventBus()


async def _authenticate_sse_header(authorization: str | None) -> uuid.UUID:
    """Authenticate Bearer header in a short-lived DB session so SSE never pins a DB connection."""
    factory = get_session_factory()
    async with factory() as db:
        device = await authenticate_bearer_token(authorization=authorization, db=db)
        return device.owner_id


async def _sse_event_generator(
    *,
    request: Request,
    owner_id: uuid.UUID,
    last_event_id: str | None,
    keepalive_seconds: float,
) -> AsyncIterator[str]:
    queue = event_bus.subscribe(owner_id)
    # Capture replay snapshot synchronously right after subscribing (before first yield)
    # so concurrent publishes cannot cause missed or duplicated delivery.
    missed_events = event_bus.replay_since(owner_id, last_event_id)
    replayed_ids = {ev.event_id for ev in missed_events}
    try:
        yield f"retry: {RETRY_MS}\n\n"

        for missed in missed_events:
            yield missed.format_frame()

        while True:
            if await request.is_disconnected():
                break
            try:
                evt = await asyncio.wait_for(queue.get(), timeout=keepalive_seconds)
                if evt.event_id in replayed_ids:
                    replayed_ids.discard(evt.event_id)
                    continue
                yield evt.format_frame()
            except TimeoutError:
                yield ": keepalive\n\n"
    except asyncio.CancelledError:
        return
    finally:
        event_bus.unsubscribe(owner_id, queue)


@router.get("/stream")
async def stream_realtime_events(
    request: Request,
    authorization: Annotated[str | None, Header(alias="Authorization")] = None,
    last_event_id: Annotated[str | None, Header(alias="Last-Event-ID")] = None,
) -> StreamingResponse:
    """Stream realtime queue, batch, log, and device events via SSE (Authorization header only)."""
    owner_id = await _authenticate_sse_header(authorization)
    return StreamingResponse(
        _sse_event_generator(
            request=request,
            owner_id=owner_id,
            last_event_id=last_event_id,
            keepalive_seconds=KEEPALIVE_INTERVAL_SECONDS,
        ),
        media_type="text/event-stream",
        headers={
            "Cache-Control": "no-cache",
            "Connection": "keep-alive",
            "X-Accel-Buffering": "no",
        },
    )
