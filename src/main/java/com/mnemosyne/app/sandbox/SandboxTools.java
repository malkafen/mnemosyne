package com.mnemosyne.app.sandbox;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.concurrent.TimeoutException;

record SandboxTools(SandboxCli cli, SandboxProfile profile) {
  private static final int OUTPUT_LIMIT = 64 * 1024;

  List<Object> catalog() {
    return Arrays.stream(McpTool.values()).map(t -> t.schema(profile)).toList();
  }

  Object run(McpTool tool, JsonNode args) throws Exception {
    if (tool == McpTool.CREATE) return create(args);
    String id = args.path("id").textValue();
    if (tool == McpTool.EXTEND) return extend(id, args.get("ttl").textValue());
    try (var service = cli.service(profile)) {
      return switch (tool) {
        case LIST -> service.list().stream().map(SandboxCli::view).toList();
        case INSPECT -> SandboxCli.view(service.find(id));
        case WAIT -> ready(service, service.usable(id));
        case EXEC ->
            command(service, id, args.get("argv").valueStream().map(JsonNode::textValue).toList());
        case READ_FILE ->
            command(
                service,
                id,
                List.of(
                    "head",
                    "-c",
                    String.valueOf(OUTPUT_LIMIT + 1),
                    "--",
                    args.get("path").textValue()));
        case DESTROY ->
            service.lock(() -> destroy(service, id, args.path("confirm").booleanValue()));
        case CREATE, EXTEND -> throw new IllegalStateException();
      };
    }
  }

  private Object create(JsonNode args) throws Exception {
    String os = args.get("os").textValue();
    var specs =
        profile.resolve(
            os,
            integer(args, "cpu"),
            integer(args, "ram"),
            integer(args, "disk"),
            args.path("ttl").textValue());
    var request = new SandboxService.Request(os, specs, 1, args.path("name").textValue());
    boolean dry = args.path("dryRun").booleanValue();
    try (var service = cli.service(profile)) {
      var lease = service.lock(() -> service.provision(request, dry).get(0));
      return dry ? SandboxCli.view(lease, "planned") : ready(service, lease);
    }
  }

  private Object extend(String id, String ttl) throws Exception {
    var extra = SandboxProfile.duration(ttl);
    try (var service = cli.service(profile)) {
      return service.lock(
          () ->
              SandboxCli.view(
                  service.store.extend(id, extra, profile.limits().maxTtl()), "running"));
    }
  }

  private static Integer integer(JsonNode args, String key) {
    return args.has(key) ? args.get(key).intValue() : null;
  }

  private static Object ready(SandboxService service, Lease lease) throws Exception {
    try {
      service.ready(lease);
      return SandboxCli.view(lease, "ready");
    } catch (InterruptedException interrupted) {
      throw interrupted;
    } catch (Exception failure) {
      throw new IllegalArgumentException("Guest not ready. Inspect " + lease.id(), failure);
    }
  }

  private static Object command(SandboxService service, String id, List<String> argv)
      throws Exception {
    var lease = service.store.runningGuest(id);
    var command = service.guest(lease).pinnedCommand(argv);
    try {
      return SessionExec.capture(lease, command, service.remaining(lease), OUTPUT_LIMIT);
    } catch (TimeoutException timeout) {
      throw new IllegalArgumentException("Guest command timed out", timeout);
    }
  }

  private static Object destroy(SandboxService service, String id, boolean confirm)
      throws Exception {
    var lease = service.find(id).lease();
    if (confirm) service.remove(lease);
    else service.previewRemoval(lease);
    return SandboxCli.view(lease, confirm ? "destroyed" : "would_destroy");
  }
}
