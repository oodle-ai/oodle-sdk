# SPDX-License-Identifier: Apache-2.0
"""Domain attributes: values the host application adds to the SDK's data.

The SDK names none of them. The rules are in ``spec/mcp/attributes.md``,
section 9: a provider never fails the call, a value must be an attribute
type, and a domain key never replaces a name the SDK sets.
"""

from __future__ import annotations

import logging
import time
from collections.abc import Mapping
from typing import Any, cast

from opentelemetry import baggage
from opentelemetry.context import Context

from oodle_sdk._core import semconv
from oodle_sdk._core.jsonvalue import as_sequence
from oodle_sdk.mcp.config import Settings
from oodle_sdk.mcp.message import ProviderRequest

logger = logging.getLogger("oodle_sdk.mcp")

AttributeValue = (
    str | bool | int | float | list[str] | list[bool] | list[int] | list[float]
)

# A provider failure repeats on every message. One line per minute tells
# the operator, and more would hide the rest of the log.
PROVIDER_WARNING_INTERVAL_S = 60.0


_SCALARS = (str, bool, int, float)


def is_attribute_value(value: Any) -> bool:
    if isinstance(value, _SCALARS):
        return True
    items = as_sequence(value)
    if items is None:
        return False
    if not items:
        # An empty list is a valid attribute value.
        return True
    # A homogeneous list only: bool comes before int, because a bool is an int.
    for scalar in _SCALARS:
        if type(items[0]) is scalar:
            return all(type(v) is scalar for v in items)
    return False


class DomainAttributes:
    """Resolves the domain attributes of one server or client."""

    def __init__(self, settings: Settings) -> None:
        self._settings = settings
        self._ignored_keys_warned: set[str] = set()
        # None means "never warned". A zero start would hide the first warning
        # on a host whose monotonic clock is still inside the interval.
        self._last_provider_warning: float | None = None
        self._static = self._clean(settings.attributes, "attributes")

    @property
    def wants_request(self) -> bool:
        """True when a provider is set: only then does a message need the
        ``ProviderRequest`` view, which the core would build on every message."""
        return self._settings.attributes_provider is not None

    def for_message(
        self, request: ProviderRequest | None, context: Context
    ) -> dict[str, Any]:
        """The domain attributes of one message, in precedence order."""
        values: dict[str, Any] = dict(self._static)
        for key in self._settings.baggage_attributes:
            item = baggage.get_baggage(key, context)
            if item is not None and is_attribute_value(item):
                values[key] = item
        provider = self._settings.attributes_provider
        if provider is not None and request is not None:
            values.update(self._from_provider(provider, request))
        return values

    def for_metrics(self, values: Mapping[str, Any]) -> dict[str, Any]:
        """Only the keys the host allowed on metrics: each value is a series."""
        allowed = self._settings.metric_attributes
        return {k: v for k, v in values.items() if k in allowed}

    def _from_provider(self, provider: Any, request: ProviderRequest) -> dict[str, Any]:
        try:
            result = provider(request)
        except Exception as exc:
            self._warn_provider(
                f"attributes_provider failed: {type(exc).__name__}: {exc}"
            )
            return {}
        if not isinstance(result, Mapping):
            self._warn_provider(
                "attributes_provider failed: returned "
                f"{type(result).__name__}, not a mapping"
            )
            return {}
        return self._clean(cast("Mapping[Any, Any]", result), "attributes_provider")

    def _clean(self, values: Mapping[Any, Any], source: str) -> dict[str, Any]:
        out: dict[str, Any] = {}
        for key, value in values.items():
            skey = str(key)
            if skey in semconv.SDK_SPAN_ATTRIBUTES:
                self._warn_ignored(skey)
                continue
            if not is_attribute_value(value):
                self._warn_provider(
                    f"{source}: value of {skey!r} is not an attribute type "
                    f"({type(value).__name__}); dropped"
                )
                continue
            out[skey] = as_sequence(value) if isinstance(value, tuple) else value
        return out

    def _warn_ignored(self, key: str) -> None:
        if key in self._ignored_keys_warned:
            return
        self._ignored_keys_warned.add(key)
        logger.warning("domain attribute ignored: %s is set by the SDK", key)

    def _warn_provider(self, text: str) -> None:
        now = time.monotonic()
        last = self._last_provider_warning
        if last is not None and now - last < PROVIDER_WARNING_INTERVAL_S:
            return
        self._last_provider_warning = now
        logger.warning("%s", text)
