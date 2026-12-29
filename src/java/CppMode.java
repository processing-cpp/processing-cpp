package processing.mode.cpp;
import java.io.File;
import processing.app.Base;
import processing.app.Mode;
import processing.app.RunnerListener;
import processing.app.Sketch;
import processing.app.ui.EditorException;
import processing.app.ui.EditorState;
public class CppMode extends Mode {
  public CppMode(Base base, File folder) {
    super(base, folder);
    Ts.init(folder);  // load tree-sitter native lib
    // Precompile Processing.cpp in background so first Run is fast
    new Thread(() -> warmupCache(), "cppmode-warmup").start();
  }

  public void cancelWarmup() { Process p = CppBuild.engineBuild; if (p != null) p.destroyForcibly(); }

  /** Build the engine in the background if it is missing, or older than its source. */
  private void warmupCache() {
    try {
      if (CppBuild.engineIsCurrent(getRuntimeDir(), CppBuild.engineCacheDir(getRuntimeDir(), false))) return;
      boolean win = System.getProperty("os.name", "").toLowerCase().contains("win");
      CppBuild.buildEngine(CppBuild.findGpp(win), getRuntimeDir(), false);
    } catch (Exception ignored) {}      // Run says what is wrong
  }
  @Override public String getTitle()            { return "C++"; }
  @Override public String getDefaultExtension() { return "pde"; }
  @Override public String[] getExtensions()     { return new String[] { "pde", "cpp" }; }
  @Override public String[] getIgnorable()      { return new String[] { "pde~", "cpp~" }; }
  @Override
  public CppEditor createEditor(Base base, String path, EditorState state)
      throws EditorException {
    return new CppEditor(base, path, state, this);
  }
  @Override
  public File getTemplateFolder() {
    return new File(folder, "template");
  }
  public File getRuntimeDir() {
    return new File(folder, "src");
  }
  public CppRunner handleLaunch(Sketch sketch, RunnerListener listener)
      throws Exception {
    CppBuild build  = new CppBuild(sketch, this);
    File     binary = build.compile(listener);
    if (binary == null) return null;
    File sketchFolder = sketch.getFolder();
    File runtimeDir   = getRuntimeDir();
    CppRunner runner = new CppRunner(binary, sketchFolder, runtimeDir, listener);
    runner.launch();
    return runner;
  }
  public void handleStop(CppRunner runner) {
    if (runner != null) runner.stop();
  }
}
