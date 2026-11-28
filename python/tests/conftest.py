# SPDX-License-Identifier: Apache-2.0
"""Shared test setup."""

from __future__ import annotations

import os

import pytest

ENV_KEYS = (
    "OODLE_MCP_INTENT",
    "OODLE_MCP_FEEDBACK",
    "OODLE_MCP_CAPTURE_CONTENT",
    "OODLE_MCP_MAX_CONTENT_CHARS",
    "OTEL_INSTRUMENTATION_GENAI_CAPTURE_MESSAGE_CONTENT",
)


@pytest.fixture(autouse=True)
def _clean_environment(monkeypatch: pytest.MonkeyPatch) -> None:
    """A test sees only the environment it sets itself."""
    for key in ENV_KEYS:
        if key in os.environ:
            monkeypatch.delenv(key)
