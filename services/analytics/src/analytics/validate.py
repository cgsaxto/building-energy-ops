"""``analytics-validate DIR``: checks extracts written by core-api against the contracts (ADR-0021).

Used in CI with real Java output (acceptance condition 3): for every ``manifest.json`` under DIR, the manifest
must validate, ``extract.csv.gz`` next to it must hash to the manifest's SHA-256, and the reader must accept
every value and the row count. Exits non-zero on the first failure.
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

from analytics import contracts, extract


def check(manifest_path: Path) -> int:
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    contracts.validate(manifest, "manifest.schema.json")
    data = (manifest_path.parent / "extract.csv.gz").read_bytes()
    if extract.sha256(data) != manifest["extract"]["sha256"]:
        raise extract.ContractViolationError(f"{manifest_path}: extract SHA-256 differs from the manifest")
    return len(extract.read(data, expected_rows=manifest["extract"]["rows"]))


def main(argv: list[str] | None = None) -> int:
    args = sys.argv[1:] if argv is None else argv
    if len(args) != 1:
        print("usage: analytics-validate DIR", file=sys.stderr)
        return 2
    manifests = sorted(Path(args[0]).rglob("manifest.json"))
    if not manifests:
        print(f"no manifest.json under {args[0]}", file=sys.stderr)
        return 1
    for path in manifests:
        try:
            rows = check(path)
        except Exception as e:  # report every kind of failure the same way
            print(f"FAIL {path}: {e}", file=sys.stderr)
            return 1
        print(f"ok   {path} ({rows} rows)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
