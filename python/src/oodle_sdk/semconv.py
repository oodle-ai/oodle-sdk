# SPDX-License-Identifier: Apache-2.0
"""The attribute, metric and event names the SDK records.

A host that reads the spans the SDK made, or that records the same names
on spans of its own, imports them from here: ``gen_ai.tool.call.intent``,
``error.type``, the ``TOOL_ERROR`` value (``_OTHER``), the ``gen_ai.feedback``
event, the ``gen_ai.feedback.*`` attributes and the metric names. The names come from
the OpenTelemetry semantic conventions where one exists; the proposed names
are listed in ``PROPOSED`` and documented in ``spec/mcp/attributes.md``.
"""

from oodle_sdk._core import semconv as _semconv
from oodle_sdk._core.semconv import *  # noqa: F403

__all__: list[str] = []
__all__ += _semconv.__all__
