"""Shared file/tag helpers for library scanning."""

import re
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional, Tuple

SUPPORTED_EXTS = {".flac", ".mp3"}


def is_supported_audio_file(path: Path) -> bool:
    return not path.is_symlink() and path.is_file() and path.suffix.lower() in SUPPORTED_EXTS


def file_mtime(st_mtime: float) -> datetime:
    """The tracks.file_mtime value for an os.stat st_mtime."""
    return datetime.fromtimestamp(st_mtime, tz=timezone.utc)


def parse_int_tag(value) -> Optional[int]:
    if not value:
        return None
    try:
        return int(str(value).split("/")[0])
    except Exception:
        return None


# "1", "01/02", "2 of 3", "Disc 2".
_DISC = re.compile(r"(?:cd|dis[ck])?\s*0*(\d{1,3})\s*(?:(?:/|of)\s*\d*)?", re.IGNORECASE)


def parse_disc_tag(value) -> Optional[int]:
    """The disc in a disc number tag, or None when it names none.

    A single letter is the side of a record: "A" is 1 and "B" is 2, which
    keeps the sides in order.
    """
    text = str(value or "").strip()
    if len(text) == 1 and "a" <= text.lower() <= "z":
        return ord(text.lower()) - ord("a") + 1
    match = _DISC.fullmatch(text)
    return (int(match[1]) or None) if match else None


def get_duration(path: str) -> Optional[float]:
    try:
        from mutagen import File as MutagenFile

        return getattr(MutagenFile(path).info, "length", None)
    except Exception:
        return None


def get_sample_info(path: str) -> Tuple[Optional[int], Optional[int]]:
    try:
        from mutagen import File as MutagenFile

        info = MutagenFile(path).info
        return getattr(info, "sample_rate", None), getattr(info, "channels", None)
    except Exception:
        return None, None
