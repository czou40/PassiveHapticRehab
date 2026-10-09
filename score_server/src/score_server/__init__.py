"""PHL score sync server (SCORE-DB spec, section 6).

FastAPI + stdlib sqlite3. One-way push: devices POST finished, immutable
session records; the server is the archive. Idempotent upsert keyed on
(patient_id, session_id).
"""

__version__ = "0.1.0"

SUPPORTED_API_VERSION = 1
