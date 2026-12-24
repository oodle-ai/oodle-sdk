# Oodle SDK

Open-source observability SDK for AI systems. MCP is the first module;
agent observability comes later as a sibling module in the same packages.

> **Living documentation:** when you finish a task, update the nearest
> `AGENTS.md` with what a future session needs. Keep entries short and
> delete stale ones. Every `AGENTS.md` has a `CLAUDE.md` symlink beside it.

## Where the truth is

- `docs/design/mcp.md` is the design record. A change to a decision needs
  a reason in the PR and an edit there.
- `spec/` is the contract every language implements. Change a fixture
  before you change code. `uv run spec/tools/validate_fixtures.py` checks
  the fixtures, the attribute list and the rule ids against each other.
- Names: an existing semantic-convention name when one fits, else a name
  proposed upstream in the `gen_ai` namespace, listed in
  `spec/mcp/attributes.md` section 11 and kept in ONE constants module per
  language, marked proposed. **No vendor-prefixed name in the SDK**: vendor
  attributes come from the host application through domain attributes
  (section 9). The validator refuses a vendor-prefixed key in a fixture. The
  span name `execute_tool report_bug` stays: readers query it by name.
- `spec/README.md` pins the commit of the upstream MCP conventions. To
  move it, diff `model/mcp` and the `changelog.d` fragments of
  `open-telemetry/semantic-conventions-genai` from the old pin; a name is
  `semconv` only when the upstream registry has it.
- `spec/upstream/semconv-proposal.md` is a draft. Do not file it; a
  maintainer does, or approves it first.

## Rules that are easy to break

- Runtime dependencies are the OpenTelemetry API and the instrumentation
  base only. The MCP libraries are optional peers. Never create a tracer
  or meter provider in library code.
- Content capture is **on by default**. Any new captured value goes
  through the redaction and limit rules first.
- Metrics attributes use the cardinality guard (`_OTHER`); span
  attributes keep the real value. Do not swap these.
- The size metrics and `mcp.request.size`/`mcp.response.size` measure the
  wire form of the whole JSON-RPC message (`byte_size`/`byteSize`: compact
  JSON, UTF-8): the request as the server received it and as the client
  sends it (intent and `_meta` included), the reply as the client sees it
  (after the SDK's rewrite). Not the handler's view. Fixtures assert exact
  `sum` values, and a size is recorded also with content capture off.
- The tool-size gauges (`mcp.server.tool.*.size`) are observable and read
  the server core's tool catalog at each collection. Their callbacks are
  registered once per meter (a weak map in each language), so two server
  cores in one process give one point per tool. A gauge, not a histogram
  per listing: a histogram has no point in a time range with no listing.
  `gen_ai.tool.definitions` has its own switch, not content capture, and is
  neither redacted nor cut.
- Fixtures run through the pure message-processing core, not through a
  live MCP library, so they stay deterministic across library versions.
  Library-specific behaviour (how a library answers an unknown tool) is a
  matrix test, not a fixture.

## Python package (`python/`)

- `uv sync` then `uv run pytest`, `uv run ruff check . && uv run ruff format
  --check .`, `uv run mypy`, `uv run pyright`. All four must be clean.
- `tests/harness.py` is `spec/fixtures/README.md` as code. A fixture
  failure means the core or the fixture is wrong, never the harness first.
- The core (`oodle_sdk/mcp/core.py`) never imports an MCP library. The
  adapters in `oodle_sdk/mcp/_hooks/` (`mcp_v1.py`, `mcp_v2.py`) only build
  `TransportInfo` and call `receive`/`send`; `instrumentor.py` picks one by
  the installed `mcp` major. Every patch goes through `common.patch`, which
  keeps the original on the replacement: that is what makes a second
  `instrument()` a no-op and `uninstrument()` complete.
- A library that records its own MCP spans gets them turned off (mcp 2.x
  `OpenTelemetryMiddleware` and dispatcher span, fastmcp 4 `telemetry_mode`).
  Two SERVER spans per request double every count on a dashboard. A new
  library generation needs the same check before its adapter ships.
- The live tests (`tests/live`) skip without an MCP library. Run them with
  `uv run --with "mcp>=2" python -m pytest tests/live` and with `mcp<2`,
  `fastmcp>=2,<3` and `fastmcp>=4`; CI runs that matrix. The lowest `mcp`
  1.x is the lowest release that imports on current pydantic, not the
  lowest with the hook points: older releases fail on an import pydantic
  removed. The HTTP client test (P4) needs `httpx`; `mcp>=2` depends on
  `httpx2`, so it skips there.
- The lock holds the newest OpenTelemetry, so a test run on the lock does
  not prove the floor in `pyproject.toml`. The histogram bucket advisory is
  the call that sets the floor: `create_histogram` takes it from
  `opentelemetry-api` 1.30. CI has a job on the lowest releases; raise the
  floor when a new OpenTelemetry call needs it, and move that job with it.
- `uv run --with "mcp<2" python benchmarks/overhead.py` measures the latency
  the SDK adds to one tool call, per instrumented side and with both sides
  in one process. Judge a change by that benchmark, not by a timing of one
  SDK function on its own: a saving in the SDK's code shows about two times
  larger in the benchmark, and the OpenTelemetry calls themselves
  (`start_span`, `extract`, `inject`, `end`, the histogram records) are a
  floor no adapter change moves.
- `oodle_sdk/_core/semconv.py` ends with an `__all__` that lists every
  constant, and `oodle_sdk/semconv.py` re-exports that list for hosts. A new
  name goes into both the module and the list; a test fails when one is
  missing.
- JSON values are `Any`; read them through `oodle_sdk/_core/jsonvalue.py`
  (`as_object`, `as_list`, `as_str`) so pyright strict stays clean. mypy's
  redundant-cast warning is off for that reason.
- `python/LICENSE` and `python/NOTICE` are copies of the root files, because
  the wheel must carry them. Change the root files and copy.

## TypeScript package (`typescript/`)

- `npm ci`, `npm test`, `npm run lint`, `npm run typecheck`, `npm run build`.
  Node 22.15 or later: the OpenTelemetry JS 3.x packages need it.
- The core has no attach/detach: `receive()` and `send()` return the
  context to run the handler in (`inbound.context`); the hooks and the
  harness use `context.with`. The `execute_tool` helper finds the request
  through a context key set on that context.
- vitest stays on 3.x: the peer set of vitest 4 makes npm 10.9 (Node 22)
  fail with `Cannot read properties of null (reading 'edgesOut')` on a
  fresh install.
- The log lines go through `src/core/logging.ts` (`setLogSink`); the
  logger names are part of the fixture contract.
- `@modelcontextprotocol/sdk` 1.x has no package root export. The shared
  `require` hook of `@opentelemetry/instrumentation` resolves the root and
  skips every file of the package, so `OodleMcpInstrumentation.enable()`
  installs its own `require-in-the-middle` hook named after the two files
  (`.../dist/cjs/server`, no extension, no final `index`). The ESM loader
  hook names files with the full path (`.../dist/esm/server/index.js`).
- `@oodle-ai/sdk/mcp/register` registers the ESM loader hook itself and
  imports the module through the package self-reference, so the entry does
  not bundle a second copy. The registries of the hooks live on
  `globalThis` under `Symbol.for` keys: the ESM and the CommonJS build may
  both load in one process and must share them.
- `npm run e2e` runs the zero-code mode on the built package under plain
  Node, once with `require` and once with `--import`; vitest loads modules
  itself, so it cannot cover those paths.

## Java package (`java/`)

- JDK 17 or later and Maven 3.9: `mvn test` (fixtures, unit and live
  tests), `mvn spotless:check` (`spotless:apply` fixes it). The compiler
  runs with `-Xlint:all -Werror`. CI also runs `-Dotel.version=1.32.0
  -Dmcp.version=2.2.0` on Java 17 (the floors) and the newest OpenTelemetry.
- The only runtime dependency is `opentelemetry-api`; `mcp-core` and the
  servlet API are `provided` and optional. Never add another.
- `ai.oodle.sdk.mcp` holds the core (no MCP import, except `OodleMcp` and
  `OodleMcpServlet`); `ai.oodle.sdk.mcp.hooks` holds the wrappers of the MCP
  Java SDK. `Codec` converts the 2025-11-25 records, `ModernCodec` the
  2026-07-28 ones, both through the library's own mapper. Keep the original
  id object: the library matches replies by `equals`.
- Every SDK step inside a hook goes through `Faults` (`call`, `run`,
  `fail`): a fault of the SDK must never fail a call.
- The streamable HTTP hook reads private fields by reflection
  (`DefaultMcpStreamableServerSessionFactory.requestHandlers`,
  `McpAsyncServerExchange.session`). A new MCP SDK release needs the live
  tests before the floor or the pin moves.
- A stateless server keeps no `initialize`, so `mcp.client.name` comes from
  the User-Agent there (`Java-http-client` for the Java client).
- `OodleMcp.serverCore(wrapper)` gives the core to a host that runs tools
  behind a wrapper tool. A new server hook implements `ServerHook`.
- `Semconv.java` is the constants module; `SemconvTest` checks it against
  `spec/mcp/attributes.md`.
- The `release` profile (sources, javadoc, `bc` signer, Central upload)
  runs only in `release-java.yml`; `docs/releasing.md` has the setup. The
  javadoc fails on a warning: check with `mvn -Prelease -DskipTests
  -Dgpg.skip verify`. A version change also moves `sdk.version` in
  `e2e/cross-language/java/pom.xml`.

## PHP package (`php/`)

- PHP 8.2 or later and Composer: `composer update`, then
  `vendor/bin/phpunit` (fixtures, unit and live tests),
  `vendor/bin/php-cs-fixer fix --dry-run`, `vendor/bin/phpstan analyse
  --memory-limit=1G` (level max on `src`) and the same with `-c
  phpstan.tests.neon` (level 6 on `tests`: decoded JSON is `mixed`). All
  must be clean. No lock file is committed: a library resolves against the
  host's versions. CI runs PHP 8.2 with `--prefer-lowest` (the floors) and
  8.3 and 8.4 with the newest releases.
- The only runtime dependency is `open-telemetry/api`; `mcp/sdk` is in
  `suggest` and `require-dev`, and `conflict` refuses releases before 0.10.
  Never add another. `open-telemetry/sem-conv` ^1.27 in `require-dev` keeps
  the lowest `open-telemetry/sdk` (1.1) loadable: older `sem-conv` releases
  lack a constant that SDK reads.
- `Oodle\Sdk\Mcp` holds the core (no MCP import); `Oodle\Sdk\Mcp\Hooks`
  and `OodleMcp` hold the code that uses `mcp/sdk`. JSON values are
  `json_decode` objects (`\stdClass`), never arrays, so `{}` and `[]` stay
  apart in the wire form; read them through `Oodle\Sdk\Core\Json`.
- The server hook uses the builder's extension points (event dispatcher,
  fiber context, request handler, loader); it reads the host's dispatcher
  and fiber context from private builder properties by reflection. A new
  `mcp/sdk` release needs the live tests before the floor moves.
- OpenTelemetry PHP keeps the context per fiber and warns when a fiber has
  none. The MCP library runs each handler in a fiber, so read the current
  context through `Ctx::current()`: a host error handler (or PHPUnit) can
  turn that warning into a failure.
- Every SDK step inside a hook goes through `Hooks\Faults`: a fault of the
  SDK must never fail a call.
- `Semconv.php` is the constants module; `SemconvTest` checks it against
  `spec/mcp/attributes.md`. `OODLE_SDK_SPEC_DIR` points the tests at the
  spec when the package is outside the repository.
- `release-php.yml` publishes from a `php-vX.Y.Z` tag: `git subtree split
  --prefix=php` goes to the read-only copy `oodle-ai/oodle-sdk-php` (main,
  never forced) with the tag `vX.Y.Z`, because Packagist reads only a root
  `composer.json` and Composer refuses a prefixed tag. Everything the
  package needs must be inside `php/`: `php/LICENSE` and `php/NOTICE` are
  copies of the root files (CI compares them), and README links stay inside
  the folder or are absolute. `php/.gitattributes` keeps the tests and the
  tool configs out of the Composer download.

## Cross-language e2e (`e2e/cross-language/`)

- `run.py` is stdlib only and builds its own `.venv` with `uv` on the first
  run: the client scripts spawn the server with the library's default
  environment (a short allow-list), so the server command must be a plain
  interpreter path, not `uv run`. Pass `--python` to use another one.
- The Node side links the TypeScript package with `file:../../typescript`;
  the link needs `npm run build` there first. Two copies of
  `@opentelemetry/api` load (one per `node_modules`); they share one global
  registry, so the providers and the propagator still meet.
- Every side writes the same span record (`spans_sink.py`,
  `spans_sink.mjs`, `java/src/main/java/e2e/SpansSink.java`,
  `php/spans_sink.php`); change all four when the record changes.
- The PHP side links `../../../php` through a Composer path repository and
  installs on the first PHP pairing. Its HTTP server runs under `php -S`: a
  new process per request, so the sessions live in a `FileSessionStore`
  keyed by `E2E_SESSION_KEY`, and the spans of each request append to the
  one file.
- The Java side builds once into `java/target` (the package goes to the
  local Maven repository first). Delete that folder after a change to the
  package, or `run.py` uses the old build. Its pom imports the
  OpenTelemetry BOM: the package asks for an older API than the SDK there,
  and an API older than the SDK fails at start.
- Over HTTP the Python client passes `server_url` to `instrument_client`:
  the transport object is built before the process instruments its first
  session, so the SDK's URL hint cannot reach it. A host that installs the
  SDK first (zero-code mode, or an `instrument()` earlier in the process)
  does not need it.

## Public repository

This repository is public. Nothing in it names an internal service, host,
region, deployment, dashboard, ticket, automation or tool of the company:
not in code, docs, fixtures, comments, commit messages, PR text or review
replies. Write every rule as a general one ("a host that runs tools behind a
wrapper tool"), never as the case of one internal host. The company name,
`oodle.ai`, `docs.oodle.ai`, the package names and public standards and
projects are fine. `spec/tools/check_public.py` fails CI on the terms it
knows; check commit messages and PR text by hand before each push.

## Language

Write comments, docs, test names and commit messages in ASD-STE100
Simplified Technical English. Comments give the intent and what breaks
without the rule, not the evidence that found it.
