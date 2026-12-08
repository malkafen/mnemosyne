# Rules for contributors and coding agents

- **Comments only for what the code cannot say.** No comments that retell the code, and no
  history (what changed, what it replaced, why it was fixed): that is in git. Comment only:
  - constraints and invariants the code does not show, e.g. "this must run before the
    VM is started, otherwise X", "the order of these calls matters for Y"; without one a reader takes the odd code for a
    mistake and "simplifies" it;
  - behaviour of external systems: library bugs, hypervisor or API quirks, links to the spec;
  - Javadoc on public types and methods: the API contract, so the purpose is clear without
    reading the implementation.

  Remove every other comment.
