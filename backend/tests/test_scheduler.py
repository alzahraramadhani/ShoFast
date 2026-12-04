"""Comprehensive tests for hardened per-device Stratified Random Windowing scheduler."""

from collections import Counter
from datetime import UTC, datetime, time, timedelta

import pytest

from app.services.scheduler import (
    MAX_SEARCH_DAYS,
    WIB,
    generate_random_window_slots,
    to_wib,
)


def _assert_all_slots_valid(
    slots: list[datetime],
    *,
    existing: list[datetime],
    window_start: time,
    window_end: time,
    daily_quota: int,
    min_cooldown_minutes: int,
    now_wib: datetime,
    min_lead_minutes: int = 10,
) -> None:
    earliest = to_wib(now_wib) + timedelta(minutes=min_lead_minutes)
    assert slots == sorted(slots), "Generated slots must be sorted chronologically"

    for slot in slots:
        assert slot.tzinfo == WIB
        day_start = datetime.combine(slot.date(), window_start, tzinfo=WIB)
        day_end = datetime.combine(slot.date(), window_end, tzinfo=WIB)
        assert day_start <= slot <= day_end, f"Slot {slot} outside [{day_start}, {day_end}]"
        assert slot > earliest, f"Slot {slot} violates lead time {earliest}"

    combined = sorted([to_wib(ts) for ts in existing] + slots)
    per_day = Counter(ts.date() for ts in combined)
    for day, count in per_day.items():
        assert count <= daily_quota, f"Day {day} exceeded daily_quota ({count} > {daily_quota})"

    min_gap_sec = min_cooldown_minutes * 60
    for prev, curr in zip(combined, combined[1:], strict=False):
        gap = (curr - prev).total_seconds()
        assert gap >= min_gap_sec, f"Cooldown violated: {gap}s < {min_gap_sec}s ({prev} vs {curr})"


def test_zero_items_returns_empty_list() -> None:
    result = generate_random_window_slots(
        item_count=0,
        daily_quota=5,
        window_start=time(9, 0),
        window_end=time(17, 0),
        existing_scheduled_timestamps=[],
    )
    assert result == []


@pytest.mark.parametrize(
    ("kwargs", "expected_msg"),
    [
        (
            {
                "item_count": -1,
                "daily_quota": 5,
                "window_start": time(9, 0),
                "window_end": time(17, 0),
            },
            "negatif",
        ),
        (
            {
                "item_count": 3,
                "daily_quota": 0,
                "window_start": time(9, 0),
                "window_end": time(17, 0),
            },
            "daily_quota",
        ),
        (
            {
                "item_count": 3,
                "daily_quota": -2,
                "window_start": time(9, 0),
                "window_end": time(17, 0),
            },
            "daily_quota",
        ),
        (
            {
                "item_count": 3,
                "daily_quota": 5,
                "window_start": time(9, 0),
                "window_end": time(17, 0),
                "min_cooldown_minutes": 14,
            },
            "min_cooldown_minutes",
        ),
        (
            {
                "item_count": 3,
                "daily_quota": 5,
                "window_start": time(17, 0),
                "window_end": time(9, 0),
            },
            "lebih besar",
        ),
        (
            {
                "item_count": 3,
                "daily_quota": 5,
                "window_start": time(9, 0),
                "window_end": time(9, 0),
            },
            "lebih besar",
        ),
        # Exact boundary: (5 - 1) * 45 = 180 >= 180 (09:00..12:00)
        (
            {
                "item_count": 3,
                "daily_quota": 5,
                "window_start": time(9, 0),
                "window_end": time(12, 0),
                "min_cooldown_minutes": 45,
            },
            "terlalu sempit",
        ),
        # Sub-minute window: total_window_minutes == 0
        (
            {
                "item_count": 1,
                "daily_quota": 1,
                "window_start": time(9, 0, 0),
                "window_end": time(9, 0, 30),
                "min_cooldown_minutes": 45,
            },
            "terlalu sempit",
        ),
    ],
)
def test_invalid_parameters_raise_value_error(kwargs: dict, expected_msg: str) -> None:
    with pytest.raises(ValueError, match=expected_msg):
        generate_random_window_slots(existing_scheduled_timestamps=[], **kwargs)


def test_single_day_and_multiday_spillover_respects_window_quota_and_cooldown() -> None:
    now = datetime(2026, 12, 5, 7, 30, 0, tzinfo=WIB)
    slots = generate_random_window_slots(
        item_count=23,
        daily_quota=5,
        window_start=time(9, 0),
        window_end=time(17, 0),
        existing_scheduled_timestamps=[],
        min_cooldown_minutes=45,
        now_wib=now,
    )
    assert len(slots) == 23
    _assert_all_slots_valid(
        slots,
        existing=[],
        window_start=time(9, 0),
        window_end=time(17, 0),
        daily_quota=5,
        min_cooldown_minutes=45,
        now_wib=now,
    )
    day_counts = Counter(s.date() for s in slots)
    assert len(day_counts) == 5  # 5 + 5 + 5 + 5 + 3


def test_respects_existing_slots_including_naive_and_utc_datetimes() -> None:
    now = datetime(2026, 12, 5, 8, 0, 0, tzinfo=WIB)
    # 3 existing slots on 2026-12-05: one naive WIB, one UTC (04:30 UTC == 11:30 WIB), one WIB
    existing = [
        datetime(2026, 12, 5, 9, 30, 0),  # naive -> treated as WIB 09:30
        datetime(2026, 12, 5, 4, 30, 0, tzinfo=UTC),  # 11:30 WIB
        datetime(2026, 12, 5, 14, 0, 0, tzinfo=WIB),
    ]
    slots = generate_random_window_slots(
        item_count=6,
        daily_quota=5,
        window_start=time(9, 0),
        window_end=time(17, 0),
        existing_scheduled_timestamps=existing,
        min_cooldown_minutes=45,
        now_wib=now,
    )
    assert len(slots) == 6
    _assert_all_slots_valid(
        slots,
        existing=existing,
        window_start=time(9, 0),
        window_end=time(17, 0),
        daily_quota=5,
        min_cooldown_minutes=45,
        now_wib=now,
    )
    # Today already had 3 slots, so at most 2 new slots on 2026-12-05
    today_new = [s for s in slots if s.date() == now.date()]
    assert len(today_new) == 2


def test_now_mid_window_and_after_window_end_spills_safely() -> None:
    # Mid-window at 15:40 WIB -> only ~80m left; at most 1-2 slots today, rest tomorrow
    mid_now = datetime(2026, 12, 5, 15, 40, 0, tzinfo=WIB)
    mid_slots = generate_random_window_slots(
        item_count=5,
        daily_quota=5,
        window_start=time(9, 0),
        window_end=time(17, 0),
        existing_scheduled_timestamps=[],
        min_cooldown_minutes=45,
        now_wib=mid_now,
    )
    assert len(mid_slots) == 5
    _assert_all_slots_valid(
        mid_slots,
        existing=[],
        window_start=time(9, 0),
        window_end=time(17, 0),
        daily_quota=5,
        min_cooldown_minutes=45,
        now_wib=mid_now,
    )

    # After window_end at 18:00 WIB -> all slots must start tomorrow
    late_now = datetime(2026, 12, 5, 18, 0, 0, tzinfo=WIB)
    late_slots = generate_random_window_slots(
        item_count=3,
        daily_quota=5,
        window_start=time(9, 0),
        window_end=time(17, 0),
        existing_scheduled_timestamps=[],
        min_cooldown_minutes=45,
        now_wib=late_now,
    )
    assert all(s.date() == datetime(2026, 12, 6, tzinfo=WIB).date() for s in late_slots)


def test_midnight_utc_to_wib_boundary() -> None:
    # 2026-12-05 17:05 UTC == 2026-12-06 00:05 WIB
    utc_now = datetime(2026, 12, 5, 17, 5, 0, tzinfo=UTC)
    slots = generate_random_window_slots(
        item_count=3,
        daily_quota=5,
        window_start=time(9, 0),
        window_end=time(17, 0),
        existing_scheduled_timestamps=[],
        min_cooldown_minutes=45,
        now_wib=utc_now,
    )
    assert all(s.date() == datetime(2026, 12, 6, tzinfo=WIB).date() for s in slots)


def test_circuit_breaker_max_365_days_prevents_infinite_loop() -> None:
    now = datetime(2026, 12, 5, 7, 0, 0, tzinfo=WIB)
    # Requesting more items than daily_quota * MAX_SEARCH_DAYS must fail fast with RuntimeError
    with pytest.raises(RuntimeError, match=str(MAX_SEARCH_DAYS)):
        generate_random_window_slots(
            item_count=MAX_SEARCH_DAYS + 1,
            daily_quota=1,
            window_start=time(9, 0),
            window_end=time(17, 0),
            existing_scheduled_timestamps=[],
            min_cooldown_minutes=45,
            now_wib=now,
        )

    # Also test custom small max_search_days when every day is already at quota
    existing_full = [
        datetime(2026, 12, 5, 10, 0, 0, tzinfo=WIB) + timedelta(days=offset)
        for offset in range(5)
    ]
    with pytest.raises(RuntimeError, match="5 hari"):
        generate_random_window_slots(
            item_count=1,
            daily_quota=1,
            window_start=time(9, 0),
            window_end=time(17, 0),
            existing_scheduled_timestamps=existing_full,
            min_cooldown_minutes=45,
            now_wib=now,
            max_search_days=5,
        )


def test_anti_bot_randomness_and_per_device_independence() -> None:
    """Verify Anti-Bot Rule #3: randomized minute/second slots & A53 vs A54 isolation."""
    now = datetime(2026, 12, 5, 7, 0, 0, tzinfo=WIB)
    run_a = generate_random_window_slots(
        item_count=10,
        daily_quota=5,
        window_start=time(9, 0),
        window_end=time(17, 0),
        existing_scheduled_timestamps=[],
        min_cooldown_minutes=45,
        now_wib=now,
    )
    run_b = generate_random_window_slots(
        item_count=10,
        daily_quota=5,
        window_start=time(9, 0),
        window_end=time(17, 0),
        existing_scheduled_timestamps=[],
        min_cooldown_minutes=45,
        now_wib=now,
    )
    # Distinct (hour, minute, second) tuples across independent runs (anti-static posting time)
    hms_a = [(s.hour, s.minute, s.second) for s in run_a]
    hms_b = [(s.hour, s.minute, s.second) for s in run_b]
    assert hms_a != hms_b
    # Day 1 and Day 2 within the same run must not repeat identical HH:MM:SS schedules
    assert hms_a[:5] != hms_a[5:]

    # A53 is filled today (5/5); A54 is empty and still schedules today independently
    a53_existing = [
        datetime(2026, 12, 5, 9, 10, 0, tzinfo=WIB),
        datetime(2026, 12, 5, 10, 30, 0, tzinfo=WIB),
        datetime(2026, 12, 5, 12, 0, 0, tzinfo=WIB),
        datetime(2026, 12, 5, 14, 0, 0, tzinfo=WIB),
        datetime(2026, 12, 5, 16, 0, 0, tzinfo=WIB),
    ]
    a53_next = generate_random_window_slots(
        item_count=2,
        daily_quota=5,
        window_start=time(9, 0),
        window_end=time(17, 0),
        existing_scheduled_timestamps=a53_existing,
        min_cooldown_minutes=45,
        now_wib=now,
    )
    a54_next = generate_random_window_slots(
        item_count=2,
        daily_quota=5,
        window_start=time(9, 0),
        window_end=time(17, 0),
        existing_scheduled_timestamps=[],
        min_cooldown_minutes=45,
        now_wib=now,
    )
    assert all(s.date() == datetime(2026, 12, 6, tzinfo=WIB).date() for s in a53_next)
    assert all(s.date() == datetime(2026, 12, 5, tzinfo=WIB).date() for s in a54_next)


def test_narrow_valid_window_never_overshoots_window_end() -> None:
    now = datetime(2026, 12, 5, 7, 0, 0, tzinfo=WIB)
    slots = generate_random_window_slots(
        item_count=4,
        daily_quota=1,
        window_start=time(9, 0),
        window_end=time(9, 1),
        existing_scheduled_timestamps=[],
        min_cooldown_minutes=45,
        now_wib=now,
    )
    assert len(slots) == 4
    _assert_all_slots_valid(
        slots,
        existing=[],
        window_start=time(9, 0),
        window_end=time(9, 1),
        daily_quota=1,
        min_cooldown_minutes=45,
        now_wib=now,
    )
