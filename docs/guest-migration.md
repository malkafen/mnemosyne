# Migrating Java callers of Guest

The eight-argument constructor of `com.mnemosyne.app.sandbox.Guest` has been
removed. If you use the CLI or already pass a ninth argument, no changes are
required.

Keep the original arguments in order and append `null` for the `socket`
parameter. This keeps SSH forwarding through the hypervisor to port 22 of
the guest.

```diff
-new Guest(host, port, user, key, guestKey, ip, id, stateDir)
+new Guest(host, port, user, key, guestKey, ip, id, stateDir, null)
```

Recompile callers against the updated Mnemosyne JAR. Binaries that still
invoke the eight-argument constructor will fail with `NoSuchMethodError`.
