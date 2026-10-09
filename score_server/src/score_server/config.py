from __future__ import annotations

import os
from pathlib import Path

# Default DB location: <repo>/score_server/data/scores.db — inside the repo
# dir (gitignored) regardless of the current working directory. Override with
# the SCORE_DB_PATH env var or the --db flag.
_DEFAULT_DB = Path(__file__).resolve().parents[2] / "data" / "scores.db"


class Config:
    def __init__(self, db_path: str | Path | None = None) -> None:
        resolved = db_path or os.environ.get("SCORE_DB_PATH") or _DEFAULT_DB
        self.db_path = Path(resolved).expanduser().resolve()
