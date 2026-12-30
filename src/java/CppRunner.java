package processing.mode.cpp;
import java.io.*;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import processing.app.RunnerListener;
public class CppRunner {
  private final File           binary;
  private final File           sketchFolder;
  private final File           runtimeDir;
  private final RunnerListener listener;
  private volatile Process     process;
  private volatile boolean     stopped;
  public CppRunner(File binary, File sketchFolder, File runtimeDir, RunnerListener listener) {
    this.binary       = binary;
    this.sketchFolder = sketchFolder;
    this.runtimeDir   = runtimeDir;
    this.listener     = listener;
  }
  public void launch() {
    if (!binary.exists()) {
      listener.statusError("Binary not found: " + binary.getAbsolutePath());
      return;
    }
    binary.setExecutable(true);
    new Thread(() -> {
      try {
        // It runs from the build folder, where the DLLs it needs were copied too
        ProcessBuilder pb = new ProcessBuilder(binary.getAbsolutePath());
        pb.directory(sketchFolder);
        pb.redirectErrorStream(false);
        // Pass sketch folder so loadImage/loadStrings find data/ assets
        // On Windows, add bundled DLL directory to PATH so the exe finds them at runtime
        String osName = System.getProperty("os.name", "").toLowerCase();
        if (osName.contains("win") && runtimeDir != null) {
          String existingPath = pb.environment().getOrDefault("PATH", "");
          StringBuilder winPath = new StringBuilder();
          // DLLs a sketch brings along
          winPath.append(sketchFolder.getAbsolutePath()).append(";");
          // Add WinLibs portable gcc bin (compiler runtime DLLs)
          File portableBin = new File(System.getenv("APPDATA") + "\\CppMode\\gcc\\mingw64\\bin");
          if (portableBin.exists()) winPath.append(portableBin.getAbsolutePath()).append(";");
          // Add bundled libs
          File bundledLibs = new File(runtimeDir.getParentFile(), "libs/windows-x64");
          if (bundledLibs.exists()) winPath.append(bundledLibs.getAbsolutePath()).append(";");
          winPath.append(existingPath);
          pb.environment().put("PATH", winPath.toString());
        }
        pb.environment().put("PROCESSING_SKETCH_NAME", sketchFolder.getName());
        pb.environment().put("PROCESSING_SKETCH_PATH",
            sketchFolder.getAbsolutePath().replace('\\', '/'));
        // Pass mode src/ dir so Processing.cpp can find fonts
        if (runtimeDir != null)
          // Pass the mode root (parent of src/) so fonts/ subdir is reachable
          pb.environment().put("PROCESSING_MODE_PATH",
              runtimeDir.getParentFile().getAbsolutePath().replace('\\', '/'));
        process = pb.start();
        if (stopped) process.destroyForcibly();   // Stop came before it had started
        Thread out = new Thread(() -> pipe(process.getInputStream(), System.out));
        Thread err = new Thread(() -> pipe(process.getErrorStream(), System.err));
        out.start();
        err.start();
        int code = process.waitFor();
        out.join();
        err.join();
        // stopped by the user: Windows reports that as code 1, like a failure
        if (!stopped && code != 0 && code != 137 && code != 143) listener.statusError(whyItStopped(code));
        else if (!stopped) listener.statusNotice("Sketch finished.");
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      } catch (Exception e) {
        listener.statusError("Could not launch: " + e.getMessage());
      }
    }).start();
  }
  /** Exit codes of a crash in words; the console has whatever the sketch printed. */
  private static String whyItStopped(int code) {
    return switch (code) {
      case 139, 0xC0000005 -> "The sketch crashed. It probably used a pointer that is null, or a position outside an array";
      case 136, 0xC0000094 -> "The sketch crashed. It divided a whole number by zero";
      case 134 -> "The sketch stopped because of an error. The console says which one";
      default -> "The sketch stopped with code " + code;
    };
  }
  public void stop() {
    stopped = true;
    if (process != null && process.isAlive())
      process.destroyForcibly();
  }
  private void pipe(InputStream in, PrintStream out) {
    try (BufferedReader br = new BufferedReader(new InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
      // As it comes: print() without a newline shows up right away
      char[] text = new char[4096];
      int n;
      while ((n = br.read(text)) > 0) {
        out.print(new String(text, 0, n));
        out.flush();
      }
    } catch (IOException ignored) {}
  }
}
