# SPDX-License-Identifier: Apache-2.0
"""Adapters between the MCP libraries and the pure core.

Each module here knows one library generation. It turns the library's
request objects into JSON-RPC dicts for ``ServerCore.receive`` and
``ClientCore.send``, and puts the core's answer back into the library's
types. Nothing in this package records a span or a metric itself.
"""
