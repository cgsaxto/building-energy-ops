"""Allows invoking the simulator CLI via ``python -m simulator``."""

from __future__ import annotations

from simulator import main

if __name__ == "__main__":
    raise SystemExit(main())
