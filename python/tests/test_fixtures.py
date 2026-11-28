# SPDX-License-Identifier: Apache-2.0
"""Every golden fixture in spec/fixtures runs through the core."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from tests.harness import check, fixture_paths, run_fixture


@pytest.mark.parametrize("path", fixture_paths(), ids=lambda p: p.stem)
def test_fixture(path: Path) -> None:
    fixture = json.loads(path.read_text(encoding="utf-8"))
    check(fixture, run_fixture(fixture))
