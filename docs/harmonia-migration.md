# Opening a Harmonia session

Replace calls to `new Harmonia(group, user, key, host, port, skipHostKeyCheck)`
with the following code and recompile consumers.

```java
import com.mnemosyne.app.libvirt.Harmonia;
import com.mnemosyne.app.libvirt.Hypervisor;
```

```java
try (var session = new Harmonia(group,
    Hypervisor.connect(user, key, host, port, skipHostKeyCheck))) {
    var plan = session.plan(servers, deleteDisable);
}
```

Keep the same host, port, identity and host key policy. The connection factory
can throw `IOException` or `LibvirtException`. The session takes ownership of the
connection. Closing the session closes the connection, so give each session
its own connection.
