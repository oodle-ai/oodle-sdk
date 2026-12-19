# Releasing

Each package has its own version and its own tag. A release is a tag push;
GitHub Actions builds, checks and publishes. PyPI and npm trust the workflow
through OpenID Connect, so no token of theirs is stored anywhere. Maven
Central has no such trust: its token and the signing key are secrets of one
GitHub environment, which only the publish job of the Java release can read.

| Package | Version in | Tag | Workflow | Registry |
|---|---|---|---|---|
| `oodle-sdk` (Python) | `python/pyproject.toml` | `python-vX.Y.Z` | `release-python.yml` | PyPI, trusted publishing |
| `@oodle-ai/sdk` (TypeScript) | `typescript/package.json` | `typescript-vX.Y.Z` | `release-typescript.yml` | npm, trusted publishing with provenance |
| `ai.oodle:oodle-sdk` (Java) | `java/pom.xml` | `java-vX.Y.Z` | `release-java.yml` | Maven Central, Central Portal token and a GPG signature |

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
Maven Central:

1. Sign in to <https://central.sonatype.com> with the organization's
   account and add the namespace `ai.oodle`. Verify it with the DNS TXT
   record the portal shows, on the domain `oodle.ai`. The record can go
   after the portal says the namespace is verified.
2. Under *View Account → Generate User Token*, make a user token. Its
   two parts are the values of `MAVEN_CENTRAL_USERNAME` and
   `MAVEN_CENTRAL_PASSWORD`.
3. Make a signing key for the releases and publish its public part, so
   that users and Central can check the signatures:
   `gpg --quick-gen-key "Oodle SDK releases <EMAIL>" ed25519 sign 2y`, then
   `gpg --keyserver keys.openpgp.org --send-keys <KEY ID>` (and confirm
   the e-mail that keyserver sends). `gpg --armor --export-secret-keys
   <KEY ID>` gives the value of `MAVEN_GPG_KEY`; its passphrase is
   `MAVEN_GPG_PASSPHRASE`. Keep a copy of the key offline.
4. In the repository settings, create the environment `maven-central` with
   a required reviewer, limit its *Deployment branches and tags* to
   `java-v*`, and add the four values as **environment** secrets (not
   repository secrets, which every workflow can read).

All registries:

1. Add a tag ruleset that lets only maintainers create `python-v*`,
   `typescript-v*` and `java-v*` tags. The approval gate protects the publish; the
   ruleset keeps anyone with write access from starting a release build.
2. The workflows pin every action to a commit and `.github/dependabot.yml`
   proposes the updates; review those pull requests like code, because they
   change what runs inside the publishing identity.

## Each release

1. Set the version: `version` in `python/pyproject.toml` (PEP 440, for
   example `0.1.0a1`, `0.1.0`), or `version` in `typescript/package.json`
   (semver, for example `0.1.0-alpha.1`, `0.1.0`), or `<version>` in
   `java/pom.xml` and `sdk.version` in `e2e/cross-language/java/pom.xml`.
   Keep `uv.lock` and `package-lock.json` in step (`uv lock`,
   `npm install`).
2. Move the package's lines in `CHANGELOG.md` from *Unreleased* to a new
   heading `## python X.Y.Z - YYYY-MM-DD`, `## typescript X.Y.Z - YYYY-MM-DD` or
   `## java X.Y.Z - YYYY-MM-DD`.
3. Open a pull request with those changes; merge it.
4. Tag the merge commit and push the tag:
   `git tag python-v0.1.0 && git push origin python-v0.1.0` (or
   `typescript-v0.1.0`, `java-v0.1.0`). The release workflow checks that the tag and the
   package version agree, runs the tests, builds, checks the artifact and
   waits in the environment for the approval.
5. Approve the deployment in the Actions run. The publish job uploads the
   artifact; the run's summary shows the hashes (PyPI) or the provenance
   link (npm). The Java job waits until Central has published the version;
   the search on central.sonatype.com can take some more minutes to show
   it.
6. Create the GitHub release from the tag with the changelog section as the
   text.

A failed publish leaves nothing half-done: the build job must pass before
the publish job starts, and a registry refuses a version it already has.
