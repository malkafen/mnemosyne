package com.mnemosyne.app.http;

import com.mnemosyne.app.model.Server.Seed;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CloudInitServer {

  private static HttpServer server;
  private static final String CONTEXT_PATH = "/cloud-init";
  private static final int HTTP_WORKERS = 4;
  private static final long POLL_INTERVAL_MS = 5000L;

  /**
   * Records, for one guest, that it phoned home — {@code <mnem:init state='finished'>} in its
   * domain's metadata. The guest is answered only after it returns: a 200 tells cloud-init to stop
   * trying, so a confirmation that was not written must be answered with an error it will retry.
   */
  @FunctionalInterface
  public interface PhoneHome {
    void confirm() throws Exception;
  }

  private record Registration(Seed seed, PhoneHome phoneHome) {}

  /**
   * Keyed by the seed's token, not by the VM's name: a name is unique on one hypervisor only, and
   * two groups may well each hold a {@code web-01}. Keyed by name, the second registration replaced
   * the first, whose guest was then refused its seed and the run waited out the full timeout.
   */
  private static final Map<String, Registration> seeds = new ConcurrentHashMap<>();

  /** Tokens of the seeds a guest fetched. */
  private static final Set<String> fetched = ConcurrentHashMap.newKeySet();

  /** Tokens of the seeds whose guest phoned home. */
  private static final Set<String> done = ConcurrentHashMap.newKeySet();

  private static final Logger log = LoggerFactory.getLogger(CloudInitServer.class);

  public static void register(Seed seed, PhoneHome phoneHome) {
    seeds.put(seed.token(), new Registration(seed, phoneHome));
    fetched.remove(seed.token());
    done.remove(seed.token());
    log.debug("Registered cloud-init configs for '{}'", seed.name());
    log.trace("user-data for '{}':\n{}", seed.name(), seed.userData());
    log.trace("network-config for '{}':\n{}", seed.name(), seed.networkConfig());
    log.trace("meta-data for '{}':\n{}", seed.name(), seed.metaData());
  }

  /** Forgets the seed registered under this token; an unknown or null token is a no-op. */
  public static void unregister(String token) {
    if (token == null) return;
    Registration r = seeds.remove(token);
    fetched.remove(token);
    done.remove(token);
    if (r != null) log.debug("Unregistered cloud-init configs for '{}'", r.seed().name());
  }

  /** Forgets every seed. For tests, which share this static state. */
  public static void clear() {
    seeds.clear();
    fetched.clear();
    done.clear();
  }

  private static ExecutorService httpWorkers;

  private static final ExecutorService waiter =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "cloud-init-waiter");
            t.setDaemon(true);
            return t;
          });

  /**
   * Whether this server's cloud-init reported back with {@code phone_home}.
   *
   * <p>Asked after the wait, by whoever has something to say about a single guest: a VM that never
   * phoned home was booted and nothing more, and calling it initialized in the report is wrong in
   * exactly the case the operator has to notice.
   */
  public static boolean initialized(String token) {
    return token != null && done.contains(token);
  }

  /**
   * Names of the servers still unaccounted for once the wait is over; empty when every guest
   * reported.
   */
  public static List<String> unfinished() {
    return seeds.entrySet().stream()
        .filter(e -> !done.contains(e.getKey()))
        .map(e -> e.getValue().seed().name())
        .sorted()
        .toList();
  }

  /** Waits until every registered guest phoned home or {@code timeout} passed; false on timeout. */
  public static Future<Boolean> waitForCloudInit(Duration timeout) {
    return waiter.submit(() -> pollCloudInit(timeout, POLL_INTERVAL_MS));
  }

  static boolean pollCloudInit(Duration timeout, long pollIntervalMs) throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();

    while (!done.containsAll(seeds.keySet())) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        reportTimeout(timeout);
        return false;
      }
      log.debug("cloud-init finished on {}/{} servers", done.size(), seeds.size());
      TimeUnit.NANOSECONDS.sleep(
          Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(pollIntervalMs)));
    }
    log.info("cloud-init finished on all {} servers", seeds.size());
    return true;
  }

  private static void reportTimeout(Duration timeout) {
    log.warn(
        "Timeout after {} min — cloud-init finished on {}/{} servers",
        timeout.toMinutes(),
        done.size(),
        seeds.size());
    seeds.forEach(
        (token, r) -> {
          if (done.contains(token)) return;
          log.warn(
              "  '{}' — {}",
              r.seed().name(),
              fetched.contains(token) ? "seed fetched, no phone_home" : "seed was never fetched");
        });
  }

  public static void start(int port) throws IOException {
    server = HttpServer.create(new InetSocketAddress(port), 0);
    server.createContext(CONTEXT_PATH, new CloudInitHandler());
    httpWorkers =
        Executors.newFixedThreadPool(
            HTTP_WORKERS,
            r -> {
              Thread t = new Thread(r, "cloud-init-http");
              t.setDaemon(true);
              return t;
            });
    server.setExecutor(httpWorkers);
    server.start();
    log.info("Cloud-Init server is running on port '{}'", port);
  }

  public static void stop() {
    waiter.shutdownNow();
    if (server == null) {
      log.debug("Cloud-Init Server was not running, nothing to stop.");
      return;
    }
    server.stop(0);
    if (httpWorkers != null) httpWorkers.shutdownNow();
    log.info("Cloud-Init Server has been stopped.");
  }

  // HTTP request handler

  public static class CloudInitHandler implements HttpHandler {

    @Override
    public void handle(HttpExchange exchange) throws IOException {
      // Expected path: /cloud-init/<serverName>/<token>/<filename>
      String[] parts = exchange.getRequestURI().getPath().split("/");
      if (parts.length < 5) {
        sendResponse(exchange, 404, "Invalid path");
        return;
      }

      String serverName = parts[2];
      String token = parts[3];
      String filename = parts[4];

      Registration registration = find(serverName, token);
      // A wrong token is answered exactly like an unknown name, so a guess learns nothing about
      // which names exist.
      if (registration == null) {
        log.warn("No seed for '{}' with the token given, refused", serverName);
        sendResponse(exchange, 404, "VM Config not found");
        return;
      }
      Seed seed = registration.seed();

      if ("phone-home".equals(filename)) {
        handlePhoneHome(exchange, serverName, token, registration.phoneHome());
        return;
      }

      log.debug("Metadata request: server={}, filename={}", serverName, filename);
      String content =
          switch (filename) {
            case "meta-data" -> seed.metaData();
            case "user-data" -> seed.userData();
            case "network-config" -> seed.networkConfig();
            case "vendor-data" -> "";
            default -> null;
          };

      if (content == null) {
        sendResponse(exchange, 404, "");
        log.error("Unknown filename '{}' requested for server '{}'", filename, serverName);
        return;
      }
      fetched.add(token);
      sendResponse(exchange, 200, content);
    }

    /**
     * The registration with this name and token. Every token is compared, in constant time, rather
     * than looked up, so the time a refusal takes says nothing about how much of a guess was right.
     */
    private static Registration find(String serverName, String token) {
      Registration found = null;
      for (Registration r : seeds.values()) {
        if (tokenMatches(r.seed().token(), token) && r.seed().name().equals(serverName)) found = r;
      }
      return found;
    }

    /**
     * Constant-time, so the time a refusal takes says nothing about how much of a guess was right.
     */
    private static boolean tokenMatches(String expected, String given) {
      return MessageDigest.isEqual(
          expected.getBytes(StandardCharsets.UTF_8), given.getBytes(StandardCharsets.UTF_8));
    }

    private void sendResponse(HttpExchange exchange, int statusCode, String response)
        throws IOException {
      byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
      exchange.sendResponseHeaders(statusCode, bytes.length);
      try (OutputStream os = exchange.getResponseBody()) {
        os.write(bytes);
      }
    }

    private void handlePhoneHome(
        HttpExchange exchange, String serverName, String token, PhoneHome phoneHome)
        throws IOException {
      if (!"POST".equals(exchange.getRequestMethod())) {
        exchange.getResponseHeaders().set("Allow", "POST");
        sendResponse(exchange, 405, "phone_home must be POSTed");
        return;
      }
      // The form body (instance_id, hostname, fqdn) must be read before responding: an
      // unread request body breaks the connection, and cloud-init will count the attempt as failed.
      String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
      log.trace("phone_home body from '{}': {}", serverName, body);

      try {
        phoneHome.confirm();
      } catch (Exception e) {
        log.warn(
            "cloud-init finished on '{}', but recording it failed - asking the guest to retry: {}",
            serverName,
            e.getMessage());
        log.debug("Recording phone_home from '{}' failed", serverName, e);
        sendResponse(exchange, 500, "");
        return;
      }

      if (done.add(token)) log.debug("cloud-init finished on '{}'", serverName);
      else log.debug("Repeated phone_home from '{}'", serverName);

      sendResponse(exchange, 200, "");
    }
  }
}
