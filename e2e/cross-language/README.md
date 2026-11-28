# Cross-language end-to-end test

A client in one language calls a server in the other, and both sides are
instrumented with their `oodle-sdk` package. The test checks the contract
across the language border: one trace id, the client's CLIENT span as the
parent of the server's SERVER span (through `params._meta`), and the tool
attributes on the server span. All four pairings run: TypeScript client with
Python server, Python client with TypeScript server, and both same-language
pairs as a control; each pairing runs over stdio and over streamable HTTP
(the server on a free local port, started and stopped by `run.py`), where
the check also covers the session id, the peer address and the server
address.

```sh
# Once: the Node side, and the TypeScript package it links to.
(cd ../../typescript && npm ci && npm run build)
npm ci

# The Python side builds its own `.venv` here on the first run (with uv).
python3 run.py                          # four pairings, two transports
python3 run.py --pair ts-py --transport http
```

Each process writes its finished spans as JSON lines to the file named by
`E2E_SPANS`; the client passes `E2E_SERVER_SPANS` on to the server it spawns.
`run.py` reads both files and prints one line per pairing.
