#!/usr/bin/env python3
"""Writes a new .env for NELA's server from the .env.example next to it, with fresh secrets.

Generates the two database passwords and the TOTP encryption key; every other value is copied
from the example, and the ones still empty are listed (names only) so they can be filled in by
hand. Never prints a secret and never overwrites an existing file. Keep the result outside the
repository, with an encrypted copy in the password manager (docs/ops/staging.md, step 5).

    python infra/staging/make-env.py <output-file>                 # staging
    python infra/staging/make-env.py <output-file> --production    # infra/production/.env.example
"""
import argparse
import base64
import secrets
import sys
from pathlib import Path

GENERATED = {
    "NELA_DB_OWNER_PASSWORD": lambda: secrets.token_urlsafe(32),
    "NELA_DB_APP_PASSWORD": lambda: secrets.token_urlsafe(32),
    "NELA_TOTP_ENCRYPTION_KEY": lambda: base64.b64encode(secrets.token_bytes(32)).decode(),
    "NELA_METRICS_TOKEN": lambda: secrets.token_urlsafe(32),
}
# Optional or switched off by default; empty is a valid value for these.
MAY_STAY_EMPTY = {
    "NELA_MAIL_WEBHOOK_SECRET",
    "NELA_STRIPE_PRICE_FLAT",
    "NELA_STRIPE_PRICE_PER_UNIT",
    "NELA_STRIPE_SECRET_KEY",
    "NELA_STRIPE_WEBHOOK_SECRET",
}


def render(example: str) -> tuple[str, list[str]]:
    lines, missing = [], []
    for line in example.splitlines():
        name, sep, value = line.partition("=")
        if sep and not line.lstrip().startswith("#"):
            if name in GENERATED and not value:
                line = f"{name}={GENERATED[name]()}"
            elif not value and name not in MAY_STAY_EMPTY:
                missing.append(name)
        lines.append(line)
    return "\n".join(lines) + "\n", missing


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("output", type=Path)
    parser.add_argument("--production", action="store_true")
    args = parser.parse_args()
    root = Path(__file__).resolve().parent.parent
    example = root / ("production" if args.production else "staging") / ".env.example"
    if args.output.exists():
        print(f"{args.output} exists already; not overwritten.", file=sys.stderr)
        return 1
    text, missing = render(example.read_text(encoding="utf-8"))
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(text, encoding="utf-8", newline="\n")
    try:
        args.output.chmod(0o600)
    except OSError:
        pass
    print(f"Written {args.output} with new values for: {', '.join(GENERATED)}")
    if missing:
        print("Still empty, fill in by hand: " + ", ".join(missing))
    return 0


if __name__ == "__main__":
    sys.exit(main())
