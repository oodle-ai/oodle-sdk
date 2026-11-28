# SPDX-License-Identifier: Apache-2.0
"""The constants module and the spec name the same proposed names."""

from __future__ import annotations

import re

from oodle_sdk._core import semconv
from tests.harness import SPEC_DIR


def _proposed_in_spec() -> set[str]:
    text = (SPEC_DIR / "mcp" / "attributes.md").read_text(encoding="utf-8")
    section = text.split("## 11. Proposed names", 1)[1].split(
        "### Hosts with names of their own", 1
    )[0]
    return set(re.findall(r"^\| `([a-z_.]+)` \|", section, flags=re.MULTILINE))


def test_proposed_names_equal_the_spec_table() -> None:
    assert _proposed_in_spec() == semconv.PROPOSED


def test_no_constant_carries_a_vendor_prefix() -> None:
    values = [v for k, v in vars(semconv).items() if k.isupper() and isinstance(v, str)]
    assert values, "the module exports string constants"
    assert not [v for v in values if v.startswith("oodle.")]


def test_every_proposed_name_is_an_sdk_attribute_or_signal() -> None:
    signals = {semconv.EVENT_GEN_AI_FEEDBACK, semconv.METRIC_GEN_AI_FEEDBACK_REPORTS}
    assert semconv.PROPOSED - signals <= semconv.SDK_SPAN_ATTRIBUTES
