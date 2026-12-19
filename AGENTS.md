# Rules for contributors and coding agents

- **English only** for code, comments, docs, commit messages, PRs and releases.
- **Comments only for what the code cannot say.** No comments that retell the code, and no
  history (what changed, what it replaced, why it was fixed): that is in git. Comment only:
  - constraints and invariants the code does not show, e.g. "this must run before the
    VM is started, otherwise X", "the order of these calls matters for Y"; without one a reader takes the odd code for a
    mistake and "simplifies" it;
  - behaviour of external systems: library bugs, hypervisor or API quirks, links to the spec;
  - Javadoc on public types and methods: the API contract, so the purpose is clear without
    reading the implementation.

  Remove every other comment.
- **Short, clear errors.** Give the offending flag or inventory field and the fix in one line
  when possible. Put examples and longer explanations in the help text or docs.
- **One topic per PR.** Branch from `main`, keep the diff small and merge only after CI passes.
  Never push directly to `main`.
- **Docs and changelog in the same PR.** For every user-visible change, update `README.md` or the
  relevant page in `docs/` and add a short entry under `## [Unreleased]` in [CHANGELOG.md](CHANGELOG.md).
  Include upgrade steps when flags, inventory fields or defaults change incompatibly.
- **Check the diff for private data.** Keep real hostnames, addresses, usernames, home paths,
  email addresses and credentials out of inventories, test fixtures and docs. Use examples
  such as `192.0.2.10`, `hv.example.com` and `deploy`.
- **Before a PR**, run `mvn spotless:check` and `mvn clean verify` with Java 17 and the libvirt
  client library installed. Check that the integration tests ran against the in-memory test driver.
  See [Development](README.md#development) for setup.
- **Group changes into releases.** At release time, move the unreleased entries into a dated
  version section and update the comparison links. Use the version section for release notes
  and check that the JAR and container image are available.
