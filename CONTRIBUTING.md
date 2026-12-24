# Contributing

Thank you for your interest in the Oodle SDK.

## Before you start

- Read [`docs/design/mcp.md`](docs/design/mcp.md). It is the design record.
  A pull request that changes a design decision must give the reason in its
  description and must update that file.
- Read the contract in [`spec/`](spec/). Every language package tests against
  the same golden fixtures in `spec/fixtures/`. A behaviour change starts with
  a fixture change.

## Rules for every change

1. **Tests first.** Each rule in `spec/mcp/propagation.md` has one test in each
   language. Each fixture in `spec/fixtures/` runs in each language.
2. **Names.** Use an existing semantic-convention name when one fits. A new
   name goes in the `gen_ai` namespace, in the proposed-names table of
   `spec/mcp/attributes.md` and in the one constants module of each language,
   marked proposed. The SDK records no vendor-prefixed name (`oodle.*` or
   another company's); a host application adds those through domain
   attributes.
3. **OpenTelemetry API only.** Runtime dependencies are the OpenTelemetry API
   and the instrumentation base. The MCP libraries are optional peers. The SDK
   never creates a tracer provider or a meter provider.
4. **Content safety.** New captured content goes through the redaction and
   limit rules in `spec/mcp/attributes.md`.
5. **Language.** Write code comments, documentation, test names and commit
   messages in ASD-STE100 Simplified Technical English: short sentences,
   active voice, one meaning for each word. A comment gives the intent of a
   rule and what breaks without it, not the evidence that found it.
6. **SPDX header.** Each source file starts with
   `SPDX-License-Identifier: Apache-2.0`.

## Validate the spec

```
uv run spec/tools/validate_fixtures.py
```

This checks each fixture against `spec/fixtures/fixture.schema.json`, checks
that each attribute a fixture names is documented in
`spec/mcp/attributes.md`, and checks that each propagation rule a fixture
cites exists in `spec/mcp/propagation.md`.

## Run the package checks

```
cd python && uv sync && uv run pytest && uv run ruff check . && uv run mypy
cd typescript && npm ci && npm test && npm run lint && npm run typecheck
cd java && mvn test && mvn spotless:check
cd php && composer update && vendor/bin/phpunit && vendor/bin/php-cs-fixer fix --dry-run && vendor/bin/phpstan analyse --memory-limit=1G
```

## Pull requests

- One topic for each pull request.
- Describe what changes and why. Name any intended behaviour change.
- Add a line to `CHANGELOG.md` under *Unreleased*.
- CI must be green. A maintainer reviews and merges.

## Releases

Maintainers publish releases by pushing a tag (`python-vX.Y.Z`,
`typescript-vX.Y.Z`, `java-vX.Y.Z` or `php-vX.Y.Z`). PyPI uses trusted publishing and npm
uses trusted publishing with provenance; Maven Central gets a signed bundle
with a token that only the publish job's environment holds; the PHP
release copies `php/` to the read-only repository `oodle-ai/oodle-sdk-php`,
which Packagist reads. Every publish
runs from GitHub Actions behind an environment approval. The steps are in
[`docs/releasing.md`](docs/releasing.md). See `SECURITY.md` for the
vulnerability process.
