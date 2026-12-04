"""Hardened per-device Stratified Random Windowing scheduler (WIB / Asia/Jakarta)."""

from __future__ import annotations

import random
import secrets
from collections.abc import Sequence
from datetime import datetime, time, timedelta
from zoneinfo import ZoneInfo

WIB = ZoneInfo("Asia/Jakarta")
MAX_SEARCH_DAYS = 365
DEFAULT_MIN_COOLDOWN_MINUTES = 45
MIN_ALLOWED_COOLDOWN_MINUTES = 15
DEFAULT_MIN_LEAD_MINUTES = 10

_SYSTEM_RNG = secrets.SystemRandom()


def to_wib(dt: datetime) -> datetime:
    """Normalize a naive or timezone-aware datetime to Asia/Jakarta (WIB)."""
    if dt.tzinfo is None:
        return dt.replace(tzinfo=WIB)
    return dt.astimezone(WIB)


def validate_window_parameters(
    *,
    daily_quota: int,
    window_start: time,
    window_end: time,
    min_cooldown_minutes: int = DEFAULT_MIN_COOLDOWN_MINUTES,
) -> int:
    """Validate scheduling window parameters and return total window minutes."""
    if daily_quota <= 0:
        raise ValueError("daily_quota harus >= 1.")
    if min_cooldown_minutes < MIN_ALLOWED_COOLDOWN_MINUTES:
        raise ValueError(
            f"min_cooldown_minutes minimal {MIN_ALLOWED_COOLDOWN_MINUTES} menit "
            f"(disarankan >= {DEFAULT_MIN_COOLDOWN_MINUTES} menit)."
        )

    start_sec = window_start.hour * 3600 + window_start.minute * 60 + window_start.second
    end_sec = window_end.hour * 3600 + window_end.minute * 60 + window_end.second
    if end_sec <= start_sec:
        raise ValueError("Jam selesai harus lebih besar dari jam mulai.")

    total_window_minutes = (end_sec - start_sec) // 60
    required_minutes = (daily_quota - 1) * min_cooldown_minutes
    if total_window_minutes <= 0 or required_minutes >= total_window_minutes:
        raise ValueError(
            f"Rentang waktu ({total_window_minutes} menit) terlalu sempit untuk "
            f"{daily_quota} video/hari dengan cooldown {min_cooldown_minutes} menit."
        )
    return total_window_minutes


def _is_candidate_valid(
    candidate: datetime,
    *,
    day_start: datetime,
    day_end: datetime,
    earliest_allowed: datetime,
    occupied: Sequence[datetime],
    min_cooldown_seconds: int,
) -> bool:
    if candidate < day_start or candidate > day_end:
        return False
    if candidate <= earliest_allowed:
        return False
    return all(abs((candidate - occ).total_seconds()) >= min_cooldown_seconds for occ in occupied)


def _sample_candidate(
    *,
    day_start: datetime,
    day_end: datetime,
    start_min: int,
    end_min: int,
    earliest_allowed: datetime,
    occupied: Sequence[datetime],
    min_cooldown_seconds: int,
    rng: random.Random,
    attempts: int = 20,
) -> datetime | None:
    if end_min < start_min:
        return None
    for _ in range(attempts):
        rand_min = rng.randint(start_min, end_min)
        rand_sec = rng.randint(5, 54)
        candidate = day_start + timedelta(minutes=rand_min, seconds=rand_sec)
        if _is_candidate_valid(
            candidate,
            day_start=day_start,
            day_end=day_end,
            earliest_allowed=earliest_allowed,
            occupied=occupied,
            min_cooldown_seconds=min_cooldown_seconds,
        ):
            return candidate
    return None


def generate_random_window_slots(
    item_count: int,
    daily_quota: int,
    window_start: time,
    window_end: time,
    existing_scheduled_timestamps: Sequence[datetime],
    min_cooldown_minutes: int = DEFAULT_MIN_COOLDOWN_MINUTES,
    now_wib: datetime | None = None,
    *,
    min_lead_minutes: int = DEFAULT_MIN_LEAD_MINUTES,
    max_search_days: int = MAX_SEARCH_DAYS,
    rng: random.Random | None = None,
) -> list[datetime]:
    """Generate randomized per-device WIB schedule slots via Stratified Random Windowing.

    Guarantees:
    - All returned datetimes are timezone-aware in Asia/Jakarta (WIB).
    - Every slot falls inside [window_start, window_end] WIB on its assigned day.
    - Every slot is strictly after now + min_lead_minutes.
    - Total slots per calendar day (existing + newly assigned) never exceed daily_quota.
    - Pairwise distance between any two slots (including existing) is >= min_cooldown_minutes.
    - Bounded by max_search_days circuit breaker (default 365) to prevent infinite loops.
    """
    if item_count < 0:
        raise ValueError("item_count tidak boleh negatif.")
    if item_count == 0:
        return []
    if min_lead_minutes < 0:
        raise ValueError("min_lead_minutes tidak boleh negatif.")
    if max_search_days <= 0:
        raise ValueError("max_search_days harus >= 1.")

    total_window_minutes = validate_window_parameters(
        daily_quota=daily_quota,
        window_start=window_start,
        window_end=window_end,
        min_cooldown_minutes=min_cooldown_minutes,
    )

    active_rng = rng if rng is not None else _SYSTEM_RNG
    now = to_wib(now_wib) if now_wib is not None else datetime.now(WIB)
    earliest_allowed = now + timedelta(minutes=min_lead_minutes)
    min_cooldown_seconds = min_cooldown_minutes * 60

    occupied = sorted(to_wib(ts) for ts in existing_scheduled_timestamps)
    bucket_minutes = total_window_minutes / daily_quota
    safe_margin = min(10, int(bucket_minutes * 0.15))

    results: list[datetime] = []
    current_date = now.date()

    for _ in range(max_search_days):
        if len(results) >= item_count:
            break

        day_start = datetime.combine(current_date, window_start, tzinfo=WIB)
        day_end = datetime.combine(current_date, window_end, tzinfo=WIB)

        if day_end > earliest_allowed:
            day_existing = sum(1 for occ in occupied if occ.date() == current_date)
            remaining_quota_today = max(0, daily_quota - day_existing)

            if remaining_quota_today > 0:
                picked_today = 0

                # Pass 1: Stratified bucket sampling across the active window
                for bucket_idx in range(daily_quota):
                    if len(results) >= item_count or picked_today >= remaining_quota_today:
                        break

                    raw_b_start = int(bucket_idx * bucket_minutes)
                    raw_b_end = max(raw_b_start, int((bucket_idx + 1) * bucket_minutes) - 1)

                    b_start = raw_b_start + safe_margin
                    b_end = int((bucket_idx + 1) * bucket_minutes) - safe_margin
                    if b_end <= b_start:
                        b_start, b_end = raw_b_start, raw_b_end

                    chosen_slot = _sample_candidate(
                        day_start=day_start,
                        day_end=day_end,
                        start_min=b_start,
                        end_min=b_end,
                        earliest_allowed=earliest_allowed,
                        occupied=occupied,
                        min_cooldown_seconds=min_cooldown_seconds,
                        rng=active_rng,
                        attempts=20,
                    )
                    if chosen_slot is None and (b_start != raw_b_start or b_end != raw_b_end):
                        chosen_slot = _sample_candidate(
                            day_start=day_start,
                            day_end=day_end,
                            start_min=raw_b_start,
                            end_min=raw_b_end,
                            earliest_allowed=earliest_allowed,
                            occupied=occupied,
                            min_cooldown_seconds=min_cooldown_seconds,
                            rng=active_rng,
                            attempts=20,
                        )

                    if chosen_slot is not None:
                        results.append(chosen_slot)
                        occupied.append(chosen_slot)
                        picked_today += 1

                # Pass 2: Fallback random sampling across full day window if existing slots
                # blocked specific buckets while valid cooldown-compliant gaps still exist
                while len(results) < item_count and picked_today < remaining_quota_today:
                    fallback_slot = _sample_candidate(
                        day_start=day_start,
                        day_end=day_end,
                        start_min=0,
                        end_min=max(0, total_window_minutes - 1),
                        earliest_allowed=earliest_allowed,
                        occupied=occupied,
                        min_cooldown_seconds=min_cooldown_seconds,
                        rng=active_rng,
                        attempts=40,
                    )
                    if fallback_slot is None:
                        break
                    results.append(fallback_slot)
                    occupied.append(fallback_slot)
                    picked_today += 1

        current_date += timedelta(days=1)

    if len(results) < item_count:
        raise RuntimeError(
            f"Gagal menjadwalkan semua item ({len(results)}/{item_count}) "
            f"dalam batas {max_search_days} hari."
        )

    results.sort()
    return results
