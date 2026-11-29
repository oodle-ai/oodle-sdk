# Releasing

Each package has its own version and its own tag. A release is a tag push;
GitHub Actions builds, checks and publishes. No registry token is stored in
the repository: both registries trust the workflow through OpenID Connect.

| Package | Version in | Tag | Workflow | Registry |
|---|---|---|---|---|
| `oodle-sdk` (Python) | `python/pyproject.toml` | `python-vX.Y.Z` | `release-python.yml` | PyPI, trusted publishing |
| `@oodle-ai/sdk` (TypeScript) | `typescript/package.json` | `typescript-vX.Y.Z` | `release-typescript.yml` | npm, trusted publishing with provenance |

## One-time setup (a maintainer with registry access)

PyPI:

1. On <https://pypi.org/manage/account/publishing/>, add a *pending
   publisher* for project `oodle-sdk`: owner `oodle-ai`, repository
   `oodle-sdk`, workflow `release-python.yml`, environment `pypi`. The first
   publish creates the project and binds the publisher to it.
2. In the repository settings, create the environment `pypi` with a
   required reviewer, and limit its *Deployment branches and tags* to
   `python-v*`. The publish job waits for the approval.

npm:

1. Create the organization scope `@oodle-ai` on npm, or confirm it exists.
2. For the package `@oodle-ai/sdk`, under *Settings → Trusted publishing*,
   add the GitHub Actions publisher: owner `oodle-ai`, repository
   `oodle-sdk`, workflow `release-typescript.yml`, environment `npm`. A
   package that does not exist yet needs one first publish by hand
   (`npm publish --access public` from a checkout of the tag) before the
   trusted publisher can be set; after that the workflow publishes. That
   first publish runs with a token on a developer machine and carries no
   provenance: use a granular access token scoped to the one package, with
   2FA on, created for that publish and revoked right after it.
3. In the repository settings, create the environment `npm` with a
   required reviewer, and limit its *Deployment branches and tags* to
   `typescript-v*`.
4. Add a tag ruleset that lets only maintainers create `python-v*` and
   `typescript-v*` tags. The approval gate protects the publish; the
   ruleset keeps anyone with write access from starting a release build.
5. The workflows pin every action to a commit and `.github/dependabot.yml`
   proposes the updates; review those pull requests like code, because they
   change what runs inside the publishing identity.

## Each release

1. Set the version: `version` in `python/pyproject.toml` (PEP 440, for
   example `0.1.0a1`, `0.1.0`), or `version` in `typescript/package.json`
   (semver, for example `0.1.0-alpha.1`, `0.1.0`). Keep `uv.lock` and
   `package-lock.json` in step (`uv lock`, `npm install`).
2. Move the package's lines in `CHANGELOG.md` from *Unreleased* to a new
   heading `## python X.Y.Z - YYYY-MM-DD` or `## typescript X.Y.Z - YYYY-MM-DD`.
3. Open a pull request with those changes; merge it.
4. Tag the merge commit and push the tag:
   `git tag python-v0.1.0 && git push origin python-v0.1.0` (or
   `typescript-v0.1.0`). The release workflow checks that the tag and the
   package version agree, runs the tests, builds, checks the artifact and
   waits in the environment for the approval.
5. Approve the deployment in the Actions run. The publish job uploads the
   artifact; the run's summary shows the hashes (PyPI) or the provenance
   link (npm).
6. Create the GitHub release from the tag with the changelog section as the
   text.

A failed publish leaves nothing half-done: the build job must pass before
the publish job starts, and a registry refuses a version it already has.
