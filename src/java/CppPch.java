package processing.mode.cpp;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A precompiled Processing.h, so g++ doesn't read the same 200,000 lines of
 * headers on every Run and every live check (about a third of the time).
 *
 * <p>g++ only accepts one made by the same compiler with the same flags, so it
 * can't ship with the mode. It is made in the background the first time it is
 * needed, in cache/pch-&lt;key&gt;/ of the mode folder; until it is ready, and
 * whenever it can't be made, sketches compile without it.
 */
final class CppPch {
  private CppPch() {}

  private static final String PREFIX = "pch-";
  private static final int KEEP = 2;    // about 150 MB each
  private static final Set<String> started = ConcurrentHashMap.newKeySet();
  private static final Map<String, String> versions = new ConcurrentHashMap<>();

  /**
   * Puts the precompiled header first on the include path of a g++ command
   * that compiles a sketch, or starts making it. The command must already hold
   * its -std, -O, -D, -m and -I arguments.
   */
  static void addTo(List<String> cmd, File runtimeDir) {
    try {
      String gpp = cmd.get(0);
      String version = versions.computeIfAbsent(gpp, CppPch::version);
      if (version.isEmpty() || version.contains("clang")) return;   // clang needs another way in

      // the generated sketch defines CALLBACK first; g++ wants that to match
      cmd.add(1, "-DCALLBACK=");
      List<String> flags = new ArrayList<>();
      for (int i = 1; i < cmd.size(); i++) {
        String a = cmd.get(i);
        if (a.equals("-I") && i + 1 < cmd.size()) { flags.add(a); flags.add(cmd.get(++i)); }
        else if (a.matches("-(std=|O|D|m|I).*") && !a.equals("-mwindows")) flags.add(a);
      }
      MessageDigest sha = MessageDigest.getInstance("SHA-1");
      sha.update((version + "\n" + String.join("\n", flags)).getBytes(StandardCharsets.UTF_8));
      for (File f : headers(runtimeDir)) sha.update(Files.readAllBytes(f.toPath()));
      String key = HexFormat.of().formatHex(sha.digest()).substring(0, 12);

      File cache = new File(runtimeDir.getParentFile(), "cache");
      File dir = new File(cache, PREFIX + key);
      if (new File(dir, "Processing.h.gch").isFile()) {
        dir.setLastModified(System.currentTimeMillis());
        cmd.add(1, dir.getAbsolutePath());
        cmd.add(1, "-I");
      } else if (started.add(key)) {
        Thread t = new Thread(() -> make(gpp, flags, runtimeDir, cache, dir), "cppmode-pch");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
      }
    } catch (Exception ignored) {}      // only ever a shortcut
  }

  private static File[] headers(File runtimeDir) {
    File[] h = runtimeDir.listFiles((d, n) -> n.endsWith(".h"));
    if (h == null) return new File[0];
    Arrays.sort(h);
    return h;
  }

  private static String version(String gpp) {
    try {
      Process p = CppBuild.toolchainEnv(new ProcessBuilder(gpp, "--version")).redirectErrorStream(true).start();
      p.getOutputStream().close();
      String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      return p.waitFor() == 0 ? out : "";
    } catch (Exception e) {
      return "";
    }
  }

  private static void make(String gpp, List<String> flags, File runtimeDir, File cache, File dir) {
    File tmp = null;
    try {
      Files.createDirectories(dir.toPath());
      // what quitting Processing in the middle of this left behind
      File[] left = dir.listFiles((d, n) -> n.endsWith(".tmp"));
      if (left != null) for (File f : left) if (System.currentTimeMillis() - f.lastModified() > 600_000) f.delete();
      tmp = File.createTempFile("making", ".tmp", dir);
      List<String> cmd = new ArrayList<>(List.of(gpp));
      cmd.addAll(flags);
      cmd.addAll(List.of("-w", "-x", "c++-header", new File(runtimeDir, "Processing.h").getAbsolutePath(),
          "-o", tmp.getAbsolutePath()));
      Process p = CppBuild.toolchainEnv(new ProcessBuilder(cmd)).redirectErrorStream(true).start();
      p.getOutputStream().close();
      p.getInputStream().readAllBytes();
      if (p.waitFor() == 0)
        Files.move(tmp.toPath(), new File(dir, "Processing.h.gch").toPath(), StandardCopyOption.REPLACE_EXISTING);
      removeOld(cache);
    } catch (Exception ignored) {
    } finally {
      if (tmp != null) tmp.delete();
    }
  }

  /** Keeps the ones used last: a changed Processing.h or g++ leaves the old one useless. */
  private static void removeOld(File cache) {
    File[] all = cache.listFiles((d, n) -> n.matches(PREFIX + "[0-9a-f]{12}"));
    if (all == null || all.length <= KEEP) return;
    Arrays.sort(all, Comparator.comparingLong(File::lastModified).reversed());
    for (int i = KEEP; i < all.length; i++) {
      File[] files = all[i].listFiles();
      if (files != null) for (File f : files) f.delete();
      all[i].delete();     // only when nothing else is in it
    }
  }
}
