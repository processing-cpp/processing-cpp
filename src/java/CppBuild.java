package processing.mode.cpp;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.regex.*;

import processing.app.RunnerListener;
import processing.app.Sketch;

/**
 * CppBuild — compiles a Processing sketch to a native binary.
 *
 * <h2>New pipeline (tree-sitter)</h2>
 * <pre>
 *   1. Concatenate all tabs into one UTF-8 string
 *   2. Sanitise (strip BOM, normalise line endings, strip raw-string digit-seps)
 *   3. TsEngine.parse()        → concrete syntax tree
 *   4. SketchAnalyzer.analyse() → SketchAnalysis (what goes where)
 *   5. SketchEmitter.emit()    → final C++ source string
 *   6. Write to buildDir/Sketch_run.cpp
 *   7. g++ compile + link
 * </pre>
 *
 * <p>The old regex-based {@code prepareCode()} / {@code Parser} / AST passes
 * are replaced by steps 3-5.  The g++ invocation (step 7) and all platform
 * detection / install-wizard logic is retained.
 */
public class CppBuild {
  // cppmode-issue6: on Windows, put the compiler's own bin folder first on PATH. Its helpers
  // (cc1plus, as, ld) sit in folders without DLLs, so without this Windows loads the
  // DLLs of whatever other mingw comes first on PATH, and the build dies with no output.
  public static ProcessBuilder toolchainEnv(ProcessBuilder pb) {
    try {
      if (!System.getProperty("os.name").toLowerCase().contains("win")) return pb;
      java.util.List<String> c = pb.command();
      if (c.isEmpty()) return pb;
      File exe = new File(c.get(0));
      String n = exe.getName().toLowerCase();
      if (!exe.isAbsolute() || exe.getParentFile() == null) return pb;
      if (!(n.contains("g++") || n.contains("gcc") || n.equals("c++.exe") || n.equals("cpp.exe"))) return pb;
      java.util.Map<String, String> env = pb.environment();   // case-insensitive on Windows
      String bin = exe.getParentFile().getAbsolutePath();
      String old = env.getOrDefault("PATH", "");
      if (!old.toLowerCase().startsWith(bin.toLowerCase() + ";"))
        env.put("PATH", bin + (old.isEmpty() ? "" : ";" + old));
    } catch (Exception ignored) {}
    return pb;
  }


  // ── Fields ────────────────────────────────────────────────────────────────

  private final Sketch sketch;
  private final CppMode mode;
  final File buildDir;
  private final File runtimeDir;

  /** Number of generated header lines before user code (for error mapping). */
  public int headerLineCount = 0;

  /** 1-based line in the combined source where each tab starts. */
  private int[] tabStartLines = {1};

  // ── Constructor ───────────────────────────────────────────────────────────

  public CppBuild(Sketch sketch, CppMode mode) {
    this.sketch     = sketch;
    this.mode       = mode;
    this.buildDir   = sketch.makeTempFolder();
    this.runtimeDir = mode != null ? mode.getRuntimeDir() : null;
  }

  // ── Public pipeline entry points ──────────────────────────────────────────

  /**
   * Full pipeline: parse → analyse → emit → write → g++.
   * Returns the compiled binary, or {@code null} on error (after notifying
   * {@code listener}).
   */
  public File compile(RunnerListener listener) throws Exception {
    checkGppAvailable(listener);

    File sketchSrc = writeSketch(listener);
    if (sketchSrc == null) return null;

    boolean isWindows = System.getProperty("os.name").toLowerCase().contains("win");
    boolean isMac     = System.getProperty("os.name").toLowerCase().contains("mac");
    String  ext       = isWindows ? ".exe" : "";
    File    binary    = new File(buildDir, sketch.getName() + ext);
    String  gpp       = findGpp(isWindows);

    String stdOverride = (listener instanceof CppEditor ce) ? ce.getSelectedCppStd() : null;
    boolean lp = useLibProcessing();
    File engine = engineCacheDir(runtimeDir, lp);
    if (!engineIsCurrent(runtimeDir, engine)) prepareEngine(gpp, lp, listener);
    List<String> cmd = buildCommand(gpp, sketchSrc, binary, isWindows, isMac, stdOverride);
    StringBuilder log = new StringBuilder();
    int exit = runCompiler(cmd, log);
    if (exit != 0 && engineDoesNotFit(log) && refitted.add(engine.getPath())) {
      new File(engine, "Processing.o").delete();
      prepareEngine(gpp, lp, listener);
      exit = runCompiler(cmd, log);
    }
    String output = log.toString();
    if (exit != 0) {
      // the first error decides what the status bar says; the ones after it often follow from it
      CppErrors.Spot spot = CppErrors.diagnose(joinedSource, output);
      CppErrors.Hit hit = spot.hit();
      int errLine = spot.line();
      String where = errLine > 0 ? tabLine(errLine) : null;

      if (hit != null) {
        printDiagnostic((where != null ? where + ": " : "") + hit.text());
        if (hit.hasPage()) printDiagnostic("More: " + hit.url());
        System.err.println();
      }
      for (String line : output.split("\n")) printDiagnostic(withTabNames(line));

      if (errLine > 0 && listener instanceof CppEditor ce) {
        final int ft = tabOf(errLine);
        final int el = Math.max(1, errLine - tabStartLines[ft] + 1);
        javax.swing.SwingUtilities.invokeLater(() -> {
          if (sketch.getCurrentCodeIndex() != ft) sketch.setCurrentCode(ft);
          ce.highlightErrorLine(el);
        });
      }
      throw new BuildFailed(hit != null ? hit.text() : firstError(output));
    }
    for (String line : output.split("\n")) printDiagnostic(withTabNames(line));   // warnings

    if (isMac) {
      unquarantine(new File(runtimeDir.getParentFile(), "libs"));
      if (useLibProcessing()) fixMacLibraryPath(binary, new File(libProcessingLibDir(), lpLibName()));
    }
    copyRuntimeAssets(binary, isWindows);
    listener.statusNotice("Built: " + binary.getName());
    return binary;
  }

  private int runCompiler(List<String> cmd, StringBuilder log) throws Exception {
    ProcessBuilder pb = toolchainEnv(new ProcessBuilder(cmd));
    pb.redirectErrorStream(true);
    pb.directory(buildDir);
    pb.environment().put("PROCESSING_SKETCH_PATH", sketch.getFolder().getAbsolutePath());
    Process proc = pb.start();
    log.setLength(0);
    log.append(new String(proc.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
    return proc.waitFor();
  }

  /**
   * The release's Processing.o was made by one g++, and another one may not be able to link
   * it: an older one lacks functions it uses, and Windows has two kinds of C library.
   */
  static boolean engineDoesNotFit(CharSequence compilerOutput) {
    return ENGINE_MISFIT.matcher(compilerOutput).find();
  }
  private static final Pattern ENGINE_MISFIT =
      Pattern.compile("Processing(_defaults)?\\.(o|cpp):.*undefined (reference|symbol)");
  /** Engines built again because of that, once each. */
  private static final Set<String> refitted = java.util.concurrent.ConcurrentHashMap.newKeySet();

  private void prepareEngine(String gpp, boolean lp, RunnerListener listener) throws Exception {
    listener.statusNotice("Getting C++ Mode ready for this computer. This happens once and takes about a minute...");
    buildEngine(gpp, runtimeDir, lp);
  }

  /** The sketch doesn't compile. The message is for the status bar; the console has the rest. */
  static class BuildFailed extends Exception {
    BuildFailed(String message) { super(message); }
  }

  /** All tabs joined together, as g++ counts lines in it. */
  private String joinedSource = "";

  private int tabOf(int joinedLine) {
    for (int i = tabStartLines.length - 1; i > 0; i--) if (joinedLine >= tabStartLines[i]) return i;
    return 0;
  }

  /** "Ball.pde:12" for a line in the joined tabs. */
  private String tabLine(int joinedLine) {
    int tab = tabOf(joinedLine);
    return sketch.getCode(tab).getFileName() + ":" + (joinedLine - tabStartLines[tab] + 1);
  }

  /** g++ sees one file called sketch.pde; name the tab and the line in it instead. */
  private String withTabNames(String line) {
    line = line.replaceFirst("^(In file included from |\\s+from )?sketch\\.pde: ", "$1");
    return SKETCH_LINE.matcher(line).replaceAll(m ->
        Matcher.quoteReplacement(tabLine(Integer.parseInt(m.group(1)))));
  }

  private static String firstError(String output) {
    for (String line : output.split("\n")) {
      int at = line.indexOf("error: ");
      if (at >= 0) return rewriteGccError(line.substring(at + 7).trim());
    }
    return "Build failed. The console has the details.";
  }

  /**
   * Run only the tree-sitter pipeline and return the generated C++ source.
   * Used by {@link CppLinter} to produce the source it passes to
   * {@code g++ -fsyntax-only}.
   */
  public static String generateSketchOutput(String sketchSource) throws Exception {
    String sanitised = sanitise(sketchSource);
    TsEngine engine = TsEngine.getOrNull();
    if (engine == null) throw new IllegalStateException("tree-sitter native library not available");
    try (TsEngine.ParseResult result = engine.parse(sanitised)) {
      SketchAnalysis analysis = SketchAnalyzer.analyse(result);
      return SketchEmitter.emit(analysis, result);
    }
  }

  // ── Sketch writing ────────────────────────────────────────────────────────

  File writeSketch(RunnerListener listener) throws Exception {
    // 1. Collect all tabs
    int tabCount = sketch.getCodeCount();
    StringBuilder raw = new StringBuilder();
    tabStartLines = new int[tabCount];
    int line = 1;
    for (int i = 0; i < tabCount; i++) {
      tabStartLines[i] = line;
      String prog = sketch.getCode(i).getProgram();
      if (prog == null) prog = "";
      raw.append(prog).append("\n");
      for (int k = 0; k < prog.length(); k++) if (prog.charAt(k) == '\n') line++;
      line++;
    }

    // 2. Sanitise
    String sanitised = sanitise(raw.toString());
    joinedSource = sanitised;

    // 3-5. Parse → analyse → emit
    TsEngine engine = TsEngine.getOrNull();
    if (engine == null) throw new Exception("tree-sitter native library not available — rebuild the .so in native/");
    String cpp;
    try (TsEngine.ParseResult result = engine.parse(sanitised)) {
      // With syntax errors there is still a partial tree, and g++ says what is wrong.
      SketchAnalysis analysis = SketchAnalyzer.analyse(result);
      headerLineCount = 0; // #line directives map errors to sketch lines
      cpp = SketchEmitter.emit(analysis, result);
    }

    // 6. Write
    buildDir.mkdirs();
    File out = new File(buildDir, "Sketch_run.cpp");
    Files.writeString(out.toPath(), cpp);
    return out;
  }

  // ── Sanitisation (kept as minimal string-level cleanup) ───────────────────

  /**
   * Minimal pre-parse sanitisation.  Unlike the old regex pipeline, this
   * does NOT transform the sketch semantics — it only normalises encoding
   * artefacts that tree-sitter would otherwise reject or misparse.
   */
  public static String sanitise(String src) {
    // Strip BOM
    if (src.startsWith("\uFEFF")) src = src.substring(1);

    // Normalise Windows line endings
    src = src.replace("\r\n", "\n").replace("\r", "\n");

    // C++14 digit separator hack: remove ' between hex/binary digits
    // (tree-sitter-cpp supports them, but some g++ versions don't)
    src = src.replaceAll("(?<=[0-9a-fA-FxXbB])'(?=[0-9a-fA-F])", "");

    // cppmode-hexcolor: #RRGGBB colors and thread("name"), before tree-sitter sees the code
    src = CppJavaSyntax.rewrite(src);  // cppmode-lexer: #RRGGBB, Math.abs, thread("name") via CppLexer

    return src;
  }

  // ── Error pattern ─────────────────────────────────────────────────────────

  private static final Pattern SKETCH_LINE = Pattern.compile("\\bsketch\\.pde:(\\d+)");

  // ── g++ error rewriting ───────────────────────────────────────────────────

  /**
   * Rewrites common g++ error messages to use Processing-friendly language.
   * Strips "Processing::" namespace prefix from user-visible messages.
   */
  public static String rewriteGccError(String msg) {
    msg = msg.replace("Processing::", "");
    msg = msg.replace("struct PSketch", "sketch").replace("PSketch::", "");
    return msg;
  }

  // ── Compiler command construction ─────────────────────────────────────────

  private List<String> buildCommand(String gpp, File src, File binary,
                                     boolean isWindows, boolean isMac,
                                     String stdOverride) throws Exception {
    String std = stdOverride != null ? stdOverride : bestCppStd(gpp);
    List<String> cmd = new ArrayList<>();
    cmd.add(gpp);
    cmd.add("-std=" + std);
    cmd.add("-O2");

    // Not libprocessing's header folder: only Processing.cpp needs it, and Windows and
    // macOS don't tell processing.h from Processing.h, so a sketch would get the wrong one.
    cmd.add("-I"); cmd.add(runtimeDir.getAbsolutePath());
    File bundledInc = new File(runtimeDir.getParentFile(), "libs/include");
    if (bundledInc.exists()) { cmd.add("-I"); cmd.add(bundledInc.getAbsolutePath()); }

    // libprocessing (wgpu) backend
    boolean lp = useLibProcessing();
    if (lp) {
      cmd.add("-DCPPMODE_BACKEND_LIBPROCESSING"); cmd.add("-DPROCESSING_HAS_STB_IMAGE"); cmd.add("-DPROCESSING_HAS_STB_TRUETYPE");
    }

    // Cached Processing.o
    File cacheDir    = engineCacheDir(runtimeDir, lp);
    File processingO = new File(cacheDir, "Processing.o");
    File defaultsO   = new File(cacheDir, "Processing_defaults.o");

    cmd.add(src.getAbsolutePath());
    if (processingO.exists()) cmd.add(processingO.getAbsolutePath());
    if (defaultsO.exists())   cmd.add(defaultsO.getAbsolutePath());

    cmd.add("-o"); cmd.add(binary.getAbsolutePath());

    // Platform link flags. After the objects: Ubuntu's g++ links with
    // --as-needed, which drops a library that nothing before it uses.
    if (isWindows) {
      addWindowsLinkFlags(cmd, runtimeDir);
    } else if (isMac) {
      addMacLinkFlags(cmd, runtimeDir);
    } else {
      addLinuxLinkFlags(cmd);
    }

    // FreeType: only when the cached Processing.o was built with it
    File ftMarker = new File(cacheDir, "freetype.flags");
    if (ftMarker.exists()) {
      for (String f : Files.readString(ftMarker.toPath()).trim().split("\\s+"))
        if (!f.isEmpty()) cmd.add(f);
    }

    if (lp) {
      // cppmode-ship: per-platform linking. Linux and macOS find the library through rpath
      // (its folder, plus next to the binary); Windows has no rpath, so the DLL is copied next to the .exe.
      File libDir = libProcessingLibDir();
      String lpOs = System.getProperty("os.name").toLowerCase();
      cmd.add("-L" + libDir.getAbsolutePath());
      if (lpOs.contains("win")) {
        File dll = new File(libDir, lpLibName());
        File nextToExe = binary.getAbsoluteFile().getParentFile();
        java.nio.file.Files.copy(dll.toPath(), new File(nextToExe, dll.getName()).toPath(),
                                 java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        copyVcRuntime(nextToExe);
      } else {
        cmd.add("-Wl,-rpath," + libDir.getAbsolutePath());
        if (!lpOs.contains("mac")) cmd.add("-Wl,-rpath,$ORIGIN");
      }
      cmd.add("-lprocessing");
    }

    // Debug flag (presence of DEBUG file in sketch folder)
    if (sketch != null && new File(sketch.getFolder(), "DEBUG").exists()) {
      cmd.add("-DPROCESSING_DEBUG");
    }

    CppPch.addTo(cmd, runtimeDir);
    return cmd;
  }

  // ── libprocessing backend ────────────────────────────────────────────────

  /** On when CPPMODE_RENDERER=libprocessing, the editor dropdown says so, or the sketch has a LIBPROCESSING file. */
  boolean useLibProcessing() {
    boolean want;
    if ("libprocessing".equalsIgnoreCase(System.getenv("CPPMODE_RENDERER"))) want = true;
    else if (selectedRenderer != null) want = "libprocessing".equalsIgnoreCase(selectedRenderer);
    else want = sketch != null && new File(sketch.getFolder(), "LIBPROCESSING").exists();
    // cppmode-ship: without the library, build with OpenGL instead of failing at link time
    if (want && libProcessingLibDir() == null) {
      if (!lpMissingReported) {
        lpMissingReported = true;
        System.err.println("[CppMode] The libprocessing renderer is selected, but its library (" + lpLibName()
            + ") wasn't found in libs/" + lpPlatform() + "/libprocessing or ~/lp-fork. Using OpenGL.");
      }
      return false;
    }
    return want;
  }

  /** Set by the editor's renderer dropdown; null means not chosen. */
  public static volatile String selectedRenderer = null;

  // cppmode-ship: where the libprocessing renderer comes from. Order: LIBPROCESSING_HOME,
  // the copy bundled in the mode (libs/<platform>/libprocessing), then ~/lp-fork for development.
  static String lpPlatform() {
    String sys = System.getProperty("os.name").toLowerCase();
    String arch = System.getProperty("os.arch").toLowerCase();
    boolean arm = arch.contains("aarch64") || arch.contains("arm64");
    if (sys.contains("win")) return "windows-x64";
    if (sys.contains("mac")) return arm ? "macos-arm64" : "macos-x64";
    return arm ? "linux-aarch64" : "linux-x64";
  }

  static String lpLibName() {
    String sys = System.getProperty("os.name").toLowerCase();
    if (sys.contains("win")) return "processing.dll";
    if (sys.contains("mac")) return "libprocessing.dylib";
    return "libprocessing.so";
  }

  /** The installed mode's folder, found from where CppMode.jar lives (mode/CppMode.jar). */
  static File modeRoot() {
    try {
      File jar = new File(CppBuild.class.getProtectionDomain().getCodeSource().getLocation().toURI());
      return jar.getParentFile().getParentFile();
    } catch (Exception e) {
      return null;
    }
  }

  static File bundledLibProcessing() {
    File root = modeRoot();
    if (root == null) return null;
    File d = new File(root, "libs/" + lpPlatform() + "/libprocessing");
    return new File(d, lpLibName()).isFile() ? d : null;
  }

  static File libProcessingHome() {
    String env = System.getenv("LIBPROCESSING_HOME");
    if (env != null && !env.isBlank()) return new File(env);
    File bundled = bundledLibProcessing();
    if (bundled != null) return bundled;
    return new File(System.getProperty("user.home"), "lp-fork");
  }

  /** The folder holding the library itself, or null when it can't be found. */
  static File libProcessingLibDir() {
    File h = libProcessingHome();
    for (File d : new File[]{h, new File(h, "target/release")})
      if (new File(d, lpLibName()).isFile()) return d;
    return null;
  }

  private static volatile boolean lpMissingReported = false;

  static List<File> libProcessingIncludes() {
    File h = libProcessingHome();
    List<File> out = new ArrayList<>();
    for (String sub : new String[]{"crates/processing_ffi/include", "crates/processing_ffi",
                                   "include", "target/include", "target/release/include"}) {
      File d = new File(h, sub);
      if (d.isDirectory()) out.add(d);
    }
    return out;
  }

  /** Where Processing.o is for this computer and renderer. */
  static File engineCacheDir(File runtimeDir, boolean lp) {
    String os = System.getProperty("os.name", "").toLowerCase();
    String name = os.contains("win") ? "windows-x64"
                : os.contains("mac") ? "macos-" + (System.getProperty("os.arch", "").contains("aarch64") ? "arm64" : "x64")
                : "linux-x64";
    return new File(runtimeDir.getParentFile(), "cache/" + name + (lp ? "-libprocessing" : ""));
  }

  /**
   * Whether Processing.o is there and, if it was built on this computer, whether it was
   * built from the source as it is now. The release's own has no note of its source, and
   * its dates say nothing after unzipping, so it is trusted.
   */
  static boolean engineIsCurrent(File runtimeDir, File cacheDir) {
    if (!new File(cacheDir, "Processing.o").exists()) return false;
    File note = new File(cacheDir, ENGINE_NOTE);
    try {
      return !note.exists() || Files.readString(note.toPath()).trim().equals(engineSource(runtimeDir));
    } catch (Exception e) {
      return true;
    }
  }
  private static final String ENGINE_NOTE = "source.txt";   // build-cache.py writes it too

  private static String engineSource(File runtimeDir) throws Exception {
    java.security.MessageDigest sha = java.security.MessageDigest.getInstance("SHA-1");
    for (String n : new String[]{"LibProcessingBackend.h", "Processing.cpp", "Processing.h", "ProcessingBackend.h", "Processing_defaults.cpp"}) {
      File f = new File(runtimeDir, n);
      if (f.exists()) sha.update(Files.readAllBytes(f.toPath()));
    }
    return java.util.HexFormat.of().formatHex(sha.digest());
  }

  /** Builds Processing.o and Processing_defaults.o on this computer. One at a time. */
  static void buildEngine(String gpp, File runtimeDir, boolean lp) throws Exception {
    synchronized (ENGINE_LOCK) {
      File cacheDir = engineCacheDir(runtimeDir, lp);
      if (engineIsCurrent(runtimeDir, cacheDir)) return;   // the other one just made it
      cacheDir.mkdirs();
      String source = engineSource(runtimeDir), std = bestCppStd(gpp);
      File ftMarker = new File(cacheDir, "freetype.flags");
      if (lp && !ftMarker.exists()) {
        // FreeType letters, when build-cache.py found FreeType for the OpenGL cache
        File gl = new File(engineCacheDir(runtimeDir, false), "freetype.flags");
        if (gl.exists()) Files.copy(gl.toPath(), ftMarker.toPath());
      }
      for (String name : new String[]{"Processing", "Processing_defaults"}) {
        File src = new File(runtimeDir, name + ".cpp");
        if (!src.exists()) continue;
        List<String> c = new ArrayList<>(List.of(gpp, "-std=" + std, "-O2", "-w", "-c",
            "-DPROCESSING_HAS_STB_IMAGE", "-DPROCESSING_HAS_STB_TRUETYPE"));
        if (lp) {
          c.add("-DCPPMODE_BACKEND_LIBPROCESSING");
          // header folder before the runtime folder (see buildCommand)
          for (File inc : libProcessingIncludes()) { c.add("-I"); c.add(inc.getAbsolutePath()); }
        }
        c.add("-I"); c.add(runtimeDir.getAbsolutePath());
        if (name.equals("Processing") && ftMarker.exists()) {
          if (new File("/usr/include/freetype2").isDirectory()) { c.add("-I/usr/include/freetype2"); c.add("-DPROCESSING_USE_FREETYPE"); }
          else ftMarker.delete();
        }
        File bundledInc = new File(runtimeDir.getParentFile(), "libs/include");
        if (bundledInc.exists()) { c.add("-I"); c.add(bundledInc.getAbsolutePath()); }
        for (String brew : new String[]{"/opt/homebrew/include", "/usr/local/include"})
          if (System.getProperty("os.name", "").contains("Mac") && new File(brew).isDirectory()) { c.add("-I"); c.add(brew); }
        c.add(src.getAbsolutePath());
        // to a file of its own first: a Run in the meantime must not link half of one
        File out = new File(cacheDir, name + ".o"), tmp = File.createTempFile(name, ".tmp", cacheDir);
        try {
          c.add("-o"); c.add(tmp.getAbsolutePath());
          Process pr = toolchainEnv(new ProcessBuilder(c)).redirectErrorStream(true).start();
          engineBuild = pr;
          String log = new String(pr.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
          if (pr.waitFor() != 0) throw new Exception("Could not build " + name + ".cpp:\n" + log);
          Files.move(tmp.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } finally {
          engineBuild = null;
          tmp.delete();
        }
      }
      Files.writeString(new File(cacheDir, ENGINE_NOTE).toPath(), source + "\n");
    }
  }
  private static final Object ENGINE_LOCK = new Object();
  static volatile Process engineBuild = null;

  static final String[] GCC_DLLS = {"libgcc_s_seh-1.dll", "libstdc++-6.dll", "libwinpthread-1.dll"};

  /** processing.dll needs Microsoft's runtime, which not every Windows has. Java brings a copy. */
  static void copyVcRuntime(File dir) {
    File dll = new File(System.getProperty("java.home"), "bin/vcruntime140.dll");
    if (dll.isFile())
      try { Files.copy(dll.toPath(), new File(dir, dll.getName()).toPath(), StandardCopyOption.REPLACE_EXISTING); }
      catch (Exception ignored) {}    // Windows may have its own
  }

  /** GLFW and GLEW come with the mode; a compiler doesn't look in its folder by itself. */
  static File bundledLibs(File runtimeDir, String platform) {
    return new File(runtimeDir.getParentFile(), "libs/" + platform);
  }

  private static void addWindowsLinkFlags(List<String> cmd, File runtimeDir) {
    cmd.add("-L" + bundledLibs(runtimeDir, "windows-x64").getAbsolutePath());
    cmd.addAll(List.of("-lglfw3", "-lglew32", "-lopengl32", "-lgdi32",
        "-lwinmm", "-mwindows", "-DGLEW_STATIC"));
  }

  /** -L and -rpath for GLFW and GLEW on a Mac: the mode's own, or else Homebrew's. An export has them next to it. */
  static void addMacLibDirs(List<String> cmd, File runtimeDir, boolean export) {
    File own = bundledLibs(runtimeDir, "macos");
    if (new File(own, "libglfw.dylib").isFile() && new File(own, "libGLEW.dylib").isFile()) {
      cmd.add("-L" + own.getAbsolutePath());
      if (!export) cmd.add("-Wl,-rpath," + own.getAbsolutePath());
    } else {
      for (String brew : new String[]{"/opt/homebrew", "/usr/local"})
        for (String d : new String[]{"/lib", "/opt/glfw/lib", "/opt/glew/lib"})
          if (new File(brew + d).isDirectory()) cmd.add("-L" + brew + d);
    }
    cmd.add("-Wl,-rpath,@executable_path");
  }

  /** macOS refuses libraries from a zip that a browser downloaded until this mark is gone. */
  private static void unquarantine(File libs) {
    try {
      new ProcessBuilder("xattr", "-dr", "com.apple.quarantine", libs.getAbsolutePath())
          .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    } catch (Exception ignored) {}
  }

  /**
   * libprocessing.dylib calls itself by its path on the machine that built it, and a
   * program linked with it looks for it there. Point the program to @rpath instead.
   */
  private static void fixMacLibraryPath(File binary, File dylib) throws Exception {
    Process p = new ProcessBuilder("otool", "-D", dylib.getAbsolutePath()).redirectErrorStream(true).start();
    String[] out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).trim().split("\n");
    p.waitFor();
    String id = out[out.length - 1].trim();
    if (!id.endsWith("/" + dylib.getName()) || id.startsWith("@rpath/")) return;
    p = new ProcessBuilder("install_name_tool", "-change", id, "@rpath/" + dylib.getName(), binary.getAbsolutePath())
        .redirectErrorStream(true).start();
    String log = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
    if (p.waitFor() != 0) throw new Exception("Could not point the sketch to libprocessing: " + log.trim());
    signForMac(binary);
  }

  /** Apple Silicon only starts signed code, and a changed file's signature is no longer right. */
  static void signForMac(File file) {
    try {
      new ProcessBuilder("codesign", "--force", "--sign", "-", file.getAbsolutePath())
          .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor();
    } catch (Exception ignored) {}
  }

  private static void addMacLinkFlags(List<String> cmd, File runtimeDir) {
    addMacLibDirs(cmd, runtimeDir, false);
    cmd.addAll(List.of(
        "-framework", "OpenGL",
        "-framework", "Cocoa",
        "-framework", "IOKit",
        "-framework", "CoreFoundation",
        "-lglfw", "-lGLEW"));
  }

  private static void addLinuxLinkFlags(List<String> cmd) {
    cmd.addAll(List.of("-lGL", "-lGLEW", "-lglfw", "-ldl", "-lm", "-lpthread"));
  }

  // ── g++ version probe ─────────────────────────────────────────────────────

  /** Returns the best C++ standard supported by the given g++. */
  public static String bestCppStd(String gpp) {
    for (String std : new String[]{"c++23", "c++2b", "c++20", "c++17"}) {
      try {
        ProcessBuilder pb = toolchainEnv(new ProcessBuilder(gpp, "-std=" + std, "-x", "c++",
            "-fsyntax-only", "-"));
        pb.redirectErrorStream(true);
        Process p = pb.start();
        p.getOutputStream().close();
        p.getInputStream().readAllBytes();
        if (p.waitFor() == 0) return std;
      } catch (Exception ignored) {}
    }
    return "c++17";
  }

  private static int gppMajorVersion(String gpp) {
    try {
      Process p = Runtime.getRuntime().exec(new String[]{gpp, "--version"});
      String out = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      Matcher m = Pattern.compile("(\\d+)\\.\\d+\\.\\d+").matcher(out);
      return m.find() ? Integer.parseInt(m.group(1)) : -1;
    } catch (Exception e) { return -1; }
  }

  // ── g++ finder ────────────────────────────────────────────────────────────

  public static String findGpp(boolean isWindows) {
    if (isWindows) {
      String appdata = System.getenv("APPDATA");
      String home    = System.getProperty("user.home", "");
      for (String p : new String[]{
          (appdata != null ? appdata : "") + "\\CppMode\\gcc\\mingw64\\bin\\g++.exe",
          "C:\\msys64\\mingw64\\bin\\g++.exe",
          "C:\\msys2\\mingw64\\bin\\g++.exe",
          home + "\\msys64\\mingw64\\bin\\g++.exe",
          "C:\\msys64\\ucrt64\\bin\\g++.exe"}) {
        if (new File(p).exists()) return p;
      }
    }
    return "g++";
  }

  // ── g++ availability check ────────────────────────────────────────────────

  private void checkGppAvailable(RunnerListener listener) throws Exception {
    String os = System.getProperty("os.name", "").toLowerCase();
    boolean isWin = os.contains("win");
    boolean isMac = os.contains("mac");
    String gpp = findGpp(isWin);

    // Quick test: can we actually invoke it?
    try {
      Process p = Runtime.getRuntime().exec(new String[]{gpp, "--version"});
      if (p.waitFor() == 0) return; // all good
    } catch (Exception ignored) {}

    // Not found — delegate to InstallWizard
    if (InstallWizard.run(listener)) return;

    String msg = isWin
        ? "g++ not found — install MSYS2 or use the auto-installer."
        : isMac
          ? "g++ not found — install via: brew install gcc"
          : "g++ not found — install via your package manager (e.g. apt install g++)";
    listener.statusError(msg);
    throw new Exception("g++ not found");
  }

  // ── Runtime asset copying ─────────────────────────────────────────────────

  private void copyRuntimeAssets(File binary, boolean isWindows)
      throws Exception {
    File sketchFolder = sketch.getFolder();

    // default.ttf
    File font = new File(runtimeDir, "default.ttf");
    if (font.exists()) {
      File dest = new File(sketchFolder, "default.ttf");
      if (!dest.exists()) Files.copy(font.toPath(), dest.toPath());
    }

    // Windows: copy bundled DLLs
    if (isWindows) {
      File bundledDir = new File(runtimeDir.getParentFile(), "libs/windows-x64");
      if (bundledDir.exists()) {
        File binaryDir = new File(binary.getParent());
        binaryDir.mkdirs();
        // g++'s own DLLs from its folder first: they have to be the ones it builds for
        for (String n : GCC_DLLS) {
          File dll = new File(new File(findGpp(true)).getParentFile(), n);
          if (dll.isFile())
            try { Files.copy(dll.toPath(), new File(binaryDir, n).toPath(), StandardCopyOption.REPLACE_EXISTING); } catch (Exception ignored) {}
        }
        File[] dlls = bundledDir.listFiles((d, n) -> n.endsWith(".dll"));
        if (dlls != null) {
          for (File dll : dlls) {
            File dest = new File(binaryDir, dll.getName());
            if (!dest.exists())
              try { Files.copy(dll.toPath(), dest.toPath()); } catch (Exception ignored) {}
          }
        }
      }
    }
  }

  // ── Diagnostic printing ───────────────────────────────────────────────────

  private static void printDiagnostic(String line) {
    String rewritten = rewriteGccError(line);
    if (line.contains("error:") || line.contains("warning:") || line.contains("note:")) {
      System.err.println(rewritten);
    } else if (!line.isBlank()) {
      System.out.println(rewritten);
    }
  }
}
