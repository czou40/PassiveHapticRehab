import uuid

import pytest
from fastapi.testclient import TestClient

from score_server.app import create_app
from score_server.config import Config
from score_server.db import Database

GAME1_RECORD = {
    "game": "Game1",
    "sessionId": str(uuid.uuid4()),
    "payload": {
        "minAngles": [10.0, 20.0],
        "maxAngles": [80.0, 90.0],
        "startTime": 1_000,
        "endTime": 2_000,
    },
}

GAME5_RECORD = {
    "game": "Game5",
    "sessionId": str(uuid.uuid4()),
    "payload": {
        "tapCounts": [12.0, 18.0],
        "startTime": 3_000,
        "endTime": 4_000,
    },
}


def make_batch(patient_id: str, records: list, api_version: int = 1) -> dict:
    return {
        "apiVersion": api_version,
        "patientId": patient_id,
        "deviceModel": "Pixel 8",
        "appVersion": "0.1.0",
        "records": records,
    }


@pytest.fixture()
def env(tmp_path):
    config = Config(tmp_path / "test.db")
    client = TestClient(create_app(config))
    db = Database(config.db_path)
    patient_id, token = db.create_patient("test patient")
    return client, db, patient_id, token


def auth(token: str) -> dict:
    return {"Authorization": f"Bearer {token}"}


def test_healthz(env):
    client, *_ = env
    r = client.get("/healthz")
    assert r.status_code == 200
    assert r.json()["status"] == "ok"


def test_missing_token_rejected(env):
    client, _, patient_id, _ = env
    r = client.post("/v1/scores", json=make_batch(patient_id, [GAME1_RECORD]))
    assert r.status_code == 401


def test_invalid_token_rejected(env):
    client, _, patient_id, _ = env
    r = client.post(
        "/v1/scores",
        json=make_batch(patient_id, [GAME1_RECORD]),
        headers=auth("phr_" + "x" * 43),
    )
    assert r.status_code == 401


def test_game1_roundtrip_and_duplicate_noop(env):
    client, db, patient_id, token = env
    batch = make_batch(patient_id, [GAME1_RECORD])
    r = client.post("/v1/scores", json=batch, headers=auth(token))
    assert r.status_code == 200, r.text
    assert r.json() == {"accepted": 1, "skipped": 0, "records": 1}

    # retry (e.g. after network failure) is a no-op
    r2 = client.post("/v1/scores", json=batch, headers=auth(token))
    assert r2.json() == {"accepted": 0, "skipped": 1, "records": 1}

    with db.connect() as conn:
        rows = conn.execute("SELECT * FROM game1_results").fetchall()
    assert len(rows) == 1
    row = rows[0]
    assert row["session_id"] == GAME1_RECORD["sessionId"]
    assert row["patient_id"] == patient_id
    # score semantics mirror ShoulderExtensionFlexionResult: avg max - avg min
    assert row["score"] == pytest.approx(70.0)
    assert row["max_score"] == pytest.approx(85.0)
    assert row["min_score"] == pytest.approx(15.0)
    assert row["num_rounds"] == 2
    assert row["start_time"] == 1_000 and row["end_time"] == 2_000


def test_game5_roundtrip(env):
    client, db, patient_id, token = env
    r = client.post("/v1/scores", json=make_batch(patient_id, [GAME5_RECORD]), headers=auth(token))
    assert r.status_code == 200, r.text
    with db.connect() as conn:
        row = conn.execute("SELECT * FROM game5_results").fetchone()
    assert row is not None
    assert row["score"] == pytest.approx(15.0)  # higher-is-better, min is 0
    assert row["min_score"] == 0.0
    assert row["num_rounds"] == 2


def test_patient_id_mismatch_forbidden(env):
    client, _, other_patient_id, token = env
    r = client.post(
        "/v1/scores",
        json=make_batch(str(uuid.uuid4()), [GAME1_RECORD]),
        headers=auth(token),
    )
    assert r.status_code == 403


def test_disabled_patient_forbidden(env):
    client, db, patient_id, token = env
    assert db.set_disabled(patient_id, True)
    r = client.post("/v1/scores", json=make_batch(patient_id, [GAME1_RECORD]), headers=auth(token))
    assert r.status_code == 403


def test_unknown_game_rejected(env):
    client, _, patient_id, token = env
    bad = dict(GAME1_RECORD, game="Game2")
    r = client.post("/v1/scores", json=make_batch(patient_id, [bad]), headers=auth(token))
    assert r.status_code == 400
    assert "Game2" in r.json()["error"]


def test_unsupported_api_version_rejected(env):
    client, _, patient_id, token = env
    r = client.post(
        "/v1/scores",
        json=make_batch(patient_id, [GAME1_RECORD], api_version=99),
        headers=auth(token),
    )
    assert r.status_code == 400
    assert "apiVersion" in r.json()["error"]


def test_invalid_payload_rejected_whole_batch(env):
    client, _, patient_id, token = env
    bad = dict(GAME1_RECORD, payload={"minAngles": [1.0], "maxAngles": [1.0, 2.0],
                                      "startTime": 1, "endTime": 2})
    r = client.post(
        "/v1/scores",
        json=make_batch(patient_id, [bad, GAME5_RECORD]),
        headers=auth(token),
    )
    assert r.status_code == 400
    with Database(env[1].path).connect() as conn:
        # atomic: the valid second record must not be stored either
        assert conn.execute("SELECT COUNT(*) c FROM game5_results").fetchone()["c"] == 0


def test_bad_window_rejected(env):
    client, _, patient_id, token = env
    bad = dict(GAME5_RECORD, payload={"tapCounts": [1.0], "startTime": 5, "endTime": 5})
    r = client.post("/v1/scores", json=make_batch(patient_id, [bad]), headers=auth(token))
    assert r.status_code == 400


def test_empty_batch_rejected(env):
    client, _, patient_id, token = env
    r = client.post("/v1/scores", json=make_batch(patient_id, []), headers=auth(token))
    assert r.status_code == 422


# ---------------------------------------------------------------------------
# Web UI / read API
# ---------------------------------------------------------------------------

def game5_session(start_ms, end_ms, tap_counts, session_id=None):
    return {
        "game": "Game5",
        "sessionId": session_id or str(uuid.uuid4()),
        "payload": {"tapCounts": tap_counts, "startTime": start_ms, "endTime": end_ms},
    }


def test_index_serves_web_ui(env):
    client, *_ = env
    r = client.get("/")
    assert r.status_code == 200
    assert "text/html" in r.headers["content-type"]
    assert "PHL Score Viewer" in r.text
    # the page itself is just the shell — data arrives via authenticated fetches
    assert "/v1/patients" in r.text


def test_read_endpoints_require_read_token(env):
    client, _, patient_id, _ = env
    assert client.get("/v1/patients").status_code == 401
    assert client.get(f"/v1/patients/{patient_id}/sessions").status_code == 401
    # a (patient) bearer token does NOT grant read access
    assert client.get("/v1/patients", headers=auth("phr_" + "y" * 43)).status_code == 401


def test_read_token_roundtrip_and_no_hash_leak(env):
    client, db, patient_id, _ = env
    read_token = db.create_read_token("clinic mac")
    r = client.get("/v1/patients", headers=auth(read_token))
    assert r.status_code == 200
    body = r.json()
    assert body["patients"], body
    p = body["patients"][0]
    assert p["patient_id"] == patient_id
    assert p["name"] == "test patient"
    assert "token_hash" not in r.text


def test_sessions_per_finger_over_time(env):
    client, db, patient_id, token = env
    read_token = db.create_read_token()
    # post two sessions with deliberately inverted start times
    r = client.post(
        "/v1/scores",
        json=make_batch(patient_id, [
            game5_session(5_000, 6_000, [10.0, 20.0, 30.0, 40.0]),
            game5_session(1_000, 2_000, [12.0, 22.0, 32.0, 42.0]),
        ]),
        headers=auth(token),
    )
    assert r.status_code == 200, r.text

    r = client.get(
        f"/v1/patients/{patient_id}/sessions?game=Game5",
        headers=auth(read_token),
    )
    assert r.status_code == 200, r.text
    body = r.json()
    assert body["patient_id"] == patient_id
    assert body["game"] == "Game5"
    assert body["fingers"] == ["index", "middle", "ring", "pinkie"]
    assert body["count"] == 2
    # oldest first, regardless of post order
    assert [s["start_time"] for s in body["sessions"]] == [1_000, 5_000]
    first = body["sessions"][0]
    assert first["per_finger"] == [12.0, 22.0, 32.0, 42.0]
    assert first["score"] == pytest.approx(27.0)
    assert first["num_rounds"] == 4
    # short sessions (fewer fingers) pass through verbatim
    client.post(
        "/v1/scores",
        json=make_batch(patient_id, [game5_session(9_000, 10_000, [5.0, 6.0])]),
        headers=auth(token),
    )
    r = client.get(
        f"/v1/patients/{patient_id}/sessions?game=Game5",
        headers=auth(read_token),
    )
    assert r.json()["sessions"][-1]["per_finger"] == [5.0, 6.0]


def test_sessions_unknown_patient_and_game(env):
    client, db, patient_id, _ = env
    read_token = db.create_read_token()
    assert client.get(
        "/v1/patients/does-not-exist/sessions", headers=auth(read_token)
    ).status_code == 404
    r = client.get(
        f"/v1/patients/{patient_id}/sessions?game=Game9",
        headers=auth(read_token),
    )
    assert r.status_code == 404
    assert "Game9" in r.json()["detail"]


def test_sessions_time_filter(env):
    client, db, patient_id, token = env
    read_token = db.create_read_token()
    client.post(
        "/v1/scores",
        json=make_batch(patient_id, [
            game5_session(1_000, 2_000, [1.0, 1.0]),
            game5_session(5_000, 6_000, [2.0, 2.0]),
            game5_session(9_000, 10_000, [3.0, 3.0]),
        ]),
        headers=auth(token),
    )
    r = client.get(
        f"/v1/patients/{patient_id}/sessions?game=Game5&from=5000",
        headers=auth(read_token),
    )
    assert [s["start_time"] for s in r.json()["sessions"]] == [5_000, 9_000]

    r = client.get(
        f"/v1/patients/{patient_id}/sessions?game=Game5&from=5000&to=5000",
        headers=auth(read_token),
    )
    assert [s["start_time"] for s in r.json()["sessions"]] == [5_000]


def test_sessions_game1_detail_shape(env):
    client, db, patient_id, token = env
    read_token = db.create_read_token()
    client.post(
        "/v1/scores",
        json=make_batch(patient_id, [dict(GAME1_RECORD)]),
        headers=auth(token),
    )
    r = client.get(
        f"/v1/patients/{patient_id}/sessions?game=Game1",
        headers=auth(read_token),
    )
    assert r.status_code == 200
    body = r.json()
    assert body["fingers"] is None
    s = body["sessions"][0]
    assert s["min_angles"] == [10.0, 20.0]
    assert s["max_angles"] == [80.0, 90.0]


def test_read_token_disabled(env):
    client, db, *_ = env
    read_token = db.create_read_token("temp")
    assert client.get("/v1/patients", headers=auth(read_token)).status_code == 200
    token_id = db.get_read_tokens()[-1]["id"]
    assert db.set_read_token_disabled(token_id, True)
    assert client.get("/v1/patients", headers=auth(read_token)).status_code == 403
    assert db.set_read_token_disabled(token_id, False)
    assert client.get("/v1/patients", headers=auth(read_token)).status_code == 200
