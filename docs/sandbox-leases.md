# Sandbox ownership

A sandbox has a random UUID, the corresponding `sb-` name with 32 lowercase hex digits,
and a versioned lease in libvirt metadata. The lease records owner, session, pool, network,
OS alias, assigned CIDR, resources, creation time and expiration time in UTC epoch seconds.
The optional `name` attribute stores a display label separately from the domain name.
The owner identifies a trusted profile. It is a selector, not access control. Give runners
access only to a dedicated lab hypervisor and a reserved address range.

Cleanup requires matching UUID, name, manager, lease, interface and the exact two new
volumes in the configured pool. A mismatch between live and persistent XML, another
domain referencing either volume, or an unexpected disk blocks cleanup. The base image
is never a cleanup target. A failed undefine leaves the disks intact. If a connection
breaks after undefine, inspect the named volumes manually. The tool never sweeps
unattached files by prefix. Avoid concurrent manual changes and storage aliases.
