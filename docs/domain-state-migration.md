# Migrating DomainState snapshots

[← README](../README.md)

Java callers that used the 9-, 10-, 11- or 12-argument constructors of
`com.mnemosyne.app.model.DomainState` must update their calls and recompile.
The public 14-argument record constructor and all component accessors are unchanged.
Keep using that constructor for snapshots that specify a CPU mode or UUID.

## Replace a constructor call

The 12-argument form took all the optional volume and initialization fields.

```java
DomainState state = new DomainState(
    name, cpu, ram, serverId, specVersion, managedBy, disks, active, autostart,
    detachedOwned, reusedPaths, init);
```

Build the same snapshot with the same values. Pass RAM in MiB and keep the root
disk first in `disks`.

```java
DomainState state = DomainState.builder(name, cpu, ram)
    .metadata(serverId, specVersion, managedBy)
    .disks(disks)
    .runtime(active, autostart)
    .detachedOwned(detachedOwned)
    .reusedPaths(reusedPaths)
    .init(init)
    .build();
```

For each shorter form, start with the example above and keep only the calls
listed below between `.runtime(...)` and `.build()`.

| Previous argument count | Calls after `.runtime(...)` |
| --- | --- |
| 9 | None |
| 10 | `.detachedOwned(detachedOwned)` |
| 11 | `.detachedOwned(detachedOwned).reusedPaths(reusedPaths)` |
| 12 | `.detachedOwned(detachedOwned).reusedPaths(reusedPaths).init(init)` |

All four forms set `cpuMode` and `uuid` to `null`. Omitted volume lists default
to empty lists. The snapshot retains the supplied lists.

Omit `.init(...)` to assume initialization finished. Use `.init(null)` when the
domain has no initialization marker. If the old call passed an `InitMarker`
variable, keep `.init(init)` even when its value may be `null`.
