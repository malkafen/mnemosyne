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
- **One problem, one issue, one branch, one PR.** Split independent problems before editing.
  Start each branch from the current `main`. Keep each fix, its regression tests, documentation
  and changelog entry together. Separate commits in one PR still mix issues, even when they
  touch the same files or were requested together.
- Before pushing, opening a PR or merging, check the entire diff against `main`, all commits
  and any issue-closing references. Split out unrelated changes first. Merge each PR only
  after its own CI passes. Never push directly to `main`.
- **Docs and changelog in the same PR.** For every user-visible change, update `README.md` or the
  relevant page in `docs/` and add a short entry under `## [Unreleased]` in [CHANGELOG.md](CHANGELOG.md).
  Include upgrade steps when flags, inventory fields or defaults change incompatibly.
- **Check the diff for private data.** Keep real hostnames, addresses, usernames, home paths,
  email addresses and credentials out of inventories, test fixtures and docs. Use examples
  such as `192.0.2.10`, `hv.example.com` and `deploy`.
- **Before a PR**, run `scripts/metrics/check` and fix every error. Run
  `mvn spotless:check` and `mvn clean verify` with JDK 17 and the libvirt
  client library installed. Check that the integration tests ran against the in-memory test driver.
  See [Development](README.md#development) for setup.
- **Group changes into releases.** At release time, move the unreleased entries into a dated
  version section and update the comparison links. Use the version section for release notes
  and check that the JAR and container image are available.

## Code size and complexity

Run `scripts/metrics/check` from the repository root with JDK 17 and Git. Fetch
`origin/main` first or set `METRICS_BASE` to a locally available base commit.
The [Development guide](README.md#development) covers setup, CI and diagnostics.

| Metric | Warning above | Error above |
| --- | ---: | ---: |
| Lines per file | 300 | 500 |
| Methods per file | 15 | 20 |
| Lines per method | 30 | 50 |
| Parameters | 3 | 5 |
| Nesting depth | 2 | 3 |
| Cyclomatic complexity | 7 | 10 |

- Limits are inclusive. Fix all errors before opening a PR, including those in unchanged
  application and checker code. Warnings are advisory. Prefer simple changes that preserve
  behavior, error messages and the order of side effects.
- Check every Java file under `src/main/java` and `scripts/metrics/src`. Test sources in
  `src/test/java` (including `*IT`) and `scripts/metrics/tests` have warning-only length limits.
  The other four limits fail on new or increased test violations. Compare by relative path,
  nested type, method signature including argument types, and metric. File metrics use only
  path and metric. A moved line keeps its history. A different method gets no allowance.
- Count physical lines, including comments and blanks. Count explicit methods and constructors
  across nested types. Measure from the declaration after leading annotations and Javadoc
  through the closing brace or semicolon. Count varargs once. Omit receivers and implicit
  record parameters. Java methods have at most one result, so Go's multiple-result metric
  has no Java equivalent. The number of `return` statements is unrestricted.
- Measure lambdas separately, outside the method count. Match them by enclosing symbol, call
  and argument position or assignment target, then source order for repeated matches.
  Nested classes and lambdas have independent control flow.
- Nesting counts `if`, loops, switch statements and expressions, ternaries, `try` and
  `synchronized`. An `else if` chain shares a level, as do `try`, its catches and `finally`.
  Complexity starts at one. Add one per `if` (including `else if`), loop, catch, ternary,
  non-default switch branch (grouped labels count once), `&&` and `||`.
- Keep generated and third-party code outside the source roots or in directories named
  `generated`, `generated-sources`, `generated-test-sources`, `vendor` or `third_party`.
  No annotation, comment or local exception list waives a limit.
- Keep refactoring focused on the issue. For a requested metrics-only refactoring, work on
  one module at a time in small PRs. Cover behavior with tests first, move declarations
  unchanged, then rewrite in a separate step.
