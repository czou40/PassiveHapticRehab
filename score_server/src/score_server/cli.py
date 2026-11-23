from __future__ import annotations

import argparse
import sys

from . import SUPPORTED_API_VERSION, __version__
from .config import Config
from .db import Database


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="score-server",
        description="PHL score sync server (SCORE-DB §6).",
    )
    parser.add_argument("--db", help="SQLite DB path (default: $SCORE_DB_PATH or score_server/data/scores.db)")
    parser.add_argument("--media-root", help="recorded-video storage root (default: $SCORE_MEDIA_PATH or score_server/data/media)")
    sub = parser.add_subparsers(dest="command", required=True)

    serve = sub.add_parser("serve", help="run the HTTP server")
    serve.add_argument("--host", default="127.0.0.1")
    serve.add_argument("--port", type=int, default=8731)

    cp = sub.add_parser("create-patient", help="create a patient + bearer token (printed once)")
    cp.add_argument("--name", default="", help="optional human-readable label")

    sub.add_parser("list-patients", help="list patients")

    for name, help_text, disabled in (
        ("disable-patient", "disable a patient's token", True),
        ("enable-patient", "re-enable a patient's token", False),
    ):
        p = sub.add_parser(name, help=help_text)
        p.add_argument("patient_id")

    crt = sub.add_parser("create-read-token", help="create a web UI read token (printed once)")
    crt.add_argument("--name", default="", help="optional human-readable label")
    sub.add_parser("list-read-tokens", help="list web UI read tokens")
    for name, help_text, disabled in (
        ("disable-read-token", "disable a web UI read token", True),
        ("enable-read-token", "re-enable a web UI read token", False),
    ):
        p = sub.add_parser(name, help=help_text)
        p.add_argument("token_id", type=int)

    args = parser.parse_args(argv)
    config = Config(args.db, args.media_root)
    db = Database(config.db_path)
    db.init()

    if args.command == "serve":
        import uvicorn

        from .app import create_app

        app = create_app(config)
        print(f"score-server v{__version__} (apiVersion {SUPPORTED_API_VERSION})")
        print(f"  db:      {config.db_path}")
        print(f"  media:   {config.media_root}")
        print(f"  web ui:  http://{args.host}:{args.port}/")
        print(f"  mapped games: Game1, Game5")
        uvicorn.run(app, host=args.host, port=args.port, log_level="info")
        return 0

    if args.command == "create-patient":
        patient_id, token = db.create_patient(args.name)
        print(f"patientId: {patient_id}")
        print(f"token:     {token}")
        print("Store both on the device (token goes in EncryptedSharedPreferences).")
        print("The token will not be shown again — only its hash is stored.")
        return 0

    if args.command == "list-patients":
        rows = db.get_patients()
        if not rows:
            print("no patients")
            return 0
        for r in rows:
            status = "disabled" if r["disabled"] else "active"
            last = r["last_seen_at"]
            print(
                f"{r['patient_id']}  {r['name'] or '-':<20} {status:<8} "
                f"last_seen={last if last is not None else 'never'}"
                + (f"  device={r['device_model']} app={r['app_version']}"
                   if r["device_model"] else "")
            )
        return 0

    if args.command in ("disable-patient", "enable-patient"):
        disabled = args.command == "disable-patient"
        if db.set_disabled(args.patient_id, disabled):
            print(f"patient {args.patient_id} {'disabled' if disabled else 'enabled'}")
            return 0
        print(f"no patient with id {args.patient_id}", file=sys.stderr)
        return 1

    if args.command == "create-read-token":
        token = db.create_read_token(args.name)
        print(f"read token: {token}")
        print("Paste it into the web UI (http://host:port/) — the browser stores it locally.")
        print("The token will not be shown again — only its hash is stored.")
        return 0

    if args.command == "list-read-tokens":
        rows = db.get_read_tokens()
        if not rows:
            print("no read tokens")
            return 0
        for r in rows:
            status = "disabled" if r["disabled"] else "active"
            print(f"{r['id']}  {r['name'] or '-':<20} {status}")
        return 0

    if args.command in ("disable-read-token", "enable-read-token"):
        disabled = args.command == "disable-read-token"
        if db.set_read_token_disabled(args.token_id, disabled):
            print(f"read token {args.token_id} {'disabled' if disabled else 'enabled'}")
            return 0
        print(f"no read token with id {args.token_id}", file=sys.stderr)
        return 1

    return 0
