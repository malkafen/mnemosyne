import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import javax.tools.SimpleJavaFileObject;

final class Sources {
  static final class File extends SimpleJavaFileObject {
    private final String path;
    private final String content;

    File(String path, String content) {
      super(Path.of(path).toUri(), Kind.SOURCE);
      this.path = path;
      this.content = content;
    }

    @Override
    public String getName() {
      return path;
    }

    @Override
    public String getCharContent(boolean ignoreEncodingErrors) {
      return content;
    }
  }

  static List<File> workingTree() throws IOException {
    List<File> files = new ArrayList<>();
    for (Scope scope : Scope.values()) {
      for (Path path : paths(scope)) files.add(readFile(path));
    }
    return validate(files, "working tree", true);
  }

  private static List<Path> paths(Scope scope) throws IOException {
    Path root = Path.of(scope.root);
    if (!Files.isDirectory(root)) throw new IOException("Missing source directory: " + root);
    try (var paths = Files.walk(root)) {
      return paths.sorted().filter(Sources::isSource).toList();
    }
  }

  private static File readFile(Path path) throws IOException {
    try {
      return new File(path.toString(), Files.readString(path));
    } catch (IOException error) {
      throw new IOException("Cannot read " + path + " as UTF-8: " + error.getMessage(), error);
    }
  }

  private static boolean isSource(Path path) {
    if (Files.isSymbolicLink(path))
      throw new IllegalArgumentException("Unexpected symlink: " + path);
    return Scope.includes(path.toString());
  }

  private static Map<String, String> blobs(String commit) throws IOException, InterruptedException {
    String tree =
        git(
            "ls-tree",
            "-rz",
            commit,
            "--",
            Scope.MAIN.root,
            Scope.TEST.root,
            Scope.TOOL.root,
            Scope.TOOL_TEST.root);
    Map<String, String> blobs = new LinkedHashMap<>();
    for (String entry : tree.split("\0")) {
      if (entry.isEmpty()) continue;
      String[] parts = entry.split("\t", 2);
      if (!Scope.includes(parts[1])) continue;
      if (!parts[0].startsWith("100")) throw new IOException("Expected a file: " + parts[1]);
      blobs.put(parts[1], parts[0].split(" ")[2]);
    }
    return blobs;
  }

  static List<File> base(String commit) throws IOException, InterruptedException {
    var blobs = blobs(commit);
    List<File> files = new ArrayList<>();
    Process process = start("cat-file", "--batch");
    try (var input = new DataInputStream(new BufferedInputStream(process.getInputStream()));
        var requests = process.getOutputStream()) {
      for (var entry : blobs.entrySet()) {
        requests.write((entry.getValue() + "\n").getBytes(UTF_8));
        requests.flush();
        files.add(readBlob(input, entry.getKey()));
      }
    }
    if (process.waitFor() != 0) throw new IOException("Cannot read Git blobs on " + commit);
    return validate(files, commit, false);
  }

  private static File readBlob(DataInputStream input, String path) throws IOException {
    StringBuilder header = new StringBuilder();
    int c;
    while ((c = input.readUnsignedByte()) != '\n') header.append((char) c);
    String[] fields = header.toString().split(" ");
    if (!fields[1].equals("blob")) throw new IOException("Cannot read base file: " + path);
    byte[] data = new byte[Integer.parseInt(fields[2])];
    input.readFully(data);
    if (input.read() != '\n') throw new IOException("Incomplete base file: " + path);
    try {
      return new File(path, UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString());
    } catch (IOException error) {
      throw new IOException("Cannot read base file " + path + " as UTF-8", error);
    }
  }

  private static List<File> validate(List<File> files, String ref, boolean current)
      throws IOException {
    Set<Scope> found = EnumSet.noneOf(Scope.class);
    for (File file : files) found.add(Scope.of(file.getName()));
    for (Scope scope : Scope.values()) {
      if (!current && (scope == Scope.TOOL || scope == Scope.TOOL_TEST)) continue;
      if (!found.contains(scope))
        throw new IOException("No Java sources in " + scope.root + " on " + ref);
    }
    return files;
  }

  static String resolve(String ref) throws IOException, InterruptedException {
    if (ref.isBlank()) throw new IOException("Set METRICS_BASE to a Git commit");
    try {
      return git("rev-parse", "--verify", "--quiet", "--end-of-options", ref + "^{commit}").strip();
    } catch (IOException error) {
      throw new IOException(
          "Cannot resolve METRICS_BASE="
              + ref
              + ". Fetch the base commit or select a local commit.",
          error);
    }
  }

  private static String git(String... args) throws IOException, InterruptedException {
    Process process = start(args);
    byte[] bytes = process.getInputStream().readAllBytes();
    if (process.waitFor() != 0) throw new IOException("Cannot run git " + String.join(" ", args));
    return UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
  }

  private static Process start(String... args) throws IOException {
    List<String> command = new ArrayList<>(List.of("git"));
    command.addAll(List.of(args));
    return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start();
  }
}
