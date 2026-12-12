# SPDX-License-Identifier: Apache-2.0
"""The cardinality guard of the client name on the server metrics."""

from __future__ import annotations

from oodle_sdk._core import semconv
from oodle_sdk.mcp.metrics import MAX_CLIENT_NAMES, ClientNames


def test_client_names_keep_the_first_names_and_fold_the_rest() -> None:
    names = ClientNames(limit=2)
    assert names.admit("claude-code") == "claude-code"
    assert names.admit("cursor") == "cursor"
    assert names.admit("made-up-1") == semconv.OTHER
    assert names.admit("made-up-2") == semconv.OTHER


def test_a_kept_name_stays_kept_after_the_limit() -> None:
    names = ClientNames(limit=1)
    assert names.admit("claude-code") == "claude-code"
    assert names.admit("cursor") == semconv.OTHER
    assert names.admit("claude-code") == "claude-code"


def test_the_default_limit_is_twenty() -> None:
    names = ClientNames()
    kept = [names.admit(f"client-{i}") for i in range(MAX_CLIENT_NAMES + 5)]
    assert MAX_CLIENT_NAMES == 20
    assert kept[:20] == [f"client-{i}" for i in range(20)]
    assert kept[20:] == [semconv.OTHER] * 5
