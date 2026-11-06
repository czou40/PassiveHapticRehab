"""PHL score sync server (SCORE-DB spec, section 6).

FastAPI + stdlib sqlite3. One-way push: devices POST finished, immutable
session records; the server is the archive. Idempotent upsert keyed on
(patient_id, session_id). A read-only web UI at / shows per-patient score
history (per-finger for Game 5), authenticated with revocable read tokens.
"""

__version__ = "0.1.0"

SUPPORTED_API_VERSION = 1
