## What changes

<!-- One paragraph. Name the package (spec, python, typescript, docs). -->

## Why

<!-- The reason. If a design decision changes, say which one and update docs/design/mcp.md. -->

## Behaviour changes

<!-- Each change a user can see: new default, new attribute, changed text. "None" is a valid answer. -->

## Checks

- [ ] Fixtures in `spec/fixtures/` cover the change, and `uv run spec/tools/validate_fixtures.py` passes
- [ ] Each propagation rule touched has its test in both languages
- [ ] No fixed attribute name changed (`spec/mcp/attributes.md`)
- [ ] `CHANGELOG.md` has a line under *Unreleased*
