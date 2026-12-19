# Sandbox snapshots

An internal snapshot captures the running VM's memory and the writable qcow2 overlay.
The read-only seed stays outside the snapshot. Use this for a checkpoint immediately
before a test. Restoring discards subsequent guest changes and resumes the captured
processes. External systems and network connections do not roll back. Stop any writers
or coordinate application checkpoints first. Keep the base image immutable.

Names use 1-63 ASCII letters, digits, dots, underscores or hyphens, starting with a
letter or digit. Each name must be unique within the sandbox. Libvirt stores it with
a `mnem-` prefix and a description containing the sandbox ID.

A snapshot keeps the original lease and expiration time. Allow additional space for
guest RAM and disk changes in the pool. Snapshot data can include credentials held in
memory. Apply the same access controls as for the guest disk.

Cleanup checks the whole snapshot set before deletion. A foreign snapshot, a different
owner or session, or a changed disk path blocks restoration and cleanup. Inspect these
conflicts on the hypervisor before retrying. The sandbox does not force a revert or
recursively delete a snapshot tree.
