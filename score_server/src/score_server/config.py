from __future__ import annotations

import os
from pathlib import Path

# Default DB location: <repo>/score_server/data/scores.db — inside the repo
# dir (gitignored) regardless of the current working directory. Override with
# the SCORE_DB_PATH env var or the --db flag.
_DEFAULT_DB = Path(__file__).resolve().parents[2] / "data" / "scores.db"
# Default media (recorded-video) root: <repo>/score_server/data/media, next to
# the DB. Override with SCORE_MEDIA_PATH or the --media-root flag.
_DEFAULT_MEDIA = Path(__file__).resolve().parents[2] / "data" / "media"


class Config:
    def __init__(
        self,
        db_path: str | Path | None = None,
        media_root: str | Path | None = None,
    ) -> None:
        resolved_db = db_path or os.environ.get("SCORE_DB_PATH") or _DEFAULT_DB
        self.db_path = Path(resolved_db).expanduser().resolve()
        resolved_media = media_root or os.environ.get("SCORE_MEDIA_PATH") or _DEFAULT_MEDIA
        self.media_root = Path(resolved_media).expanduser().resolve()
