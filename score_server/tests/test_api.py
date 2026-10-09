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
