# Sandbox snapshots

An internal snapshot captures the running VM's memory and the writable qcow2 overlay.
The read-only seed stays outside the snapshot. Use this for a checkpoint immediately
before a test. Restoring discards subsequent guest changes and resumes the captured
processes. External systems and network connections do not roll back. Stop any writers
or coordinate application checkpoints first. Keep the base image immutable.

A memory snapshot also saves the guest clock. After the revert, `sandbox restore`
waits for cloud-init, checks the sandbox ID over pinned SSH and sets the guest
clock from the runner before reporting `ready`. Keep the runner clock accurate.
The guest needs passwordless sudo and GNU `date`. It can be offline without NTP.
A missing SSH pin blocks the revert. If clock synchronization fails after the
revert, the command exits with status 1 and the guest remains restored.

Names use 1-63 ASCII letters, digits, dots, underscores or hyphens, starting with a
letter or digit. Each name must be unique within the sandbox. Libvirt stores it with
a `mnem-` prefix and a description containing the sandbox ID.

A snapshot records the lease at capture time. After `sandbox extend`, restoring
an older snapshot reapplies the current lease expiry before checking guest readiness.
All other lease fields must still match. Allow additional space for
guest RAM and disk changes in the pool. Snapshot data can include credentials held in
memory. Apply the same access controls as for the guest disk.

Cleanup checks the whole snapshot set before deletion. A foreign snapshot, a different
owner or session, or a changed disk path blocks restoration and cleanup. Inspect these
conflicts on the hypervisor before retrying. The sandbox does not force a revert or
recursively delete a snapshot tree.
