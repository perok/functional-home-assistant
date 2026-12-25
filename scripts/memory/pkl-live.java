import java.nio.file.*;
import java.util.concurrent.TimeUnit;
import org.pkl.core.*;
import org.pkl.core.project.Project;

/** What stays on the heap after each of six evaluations of a site: README.md, "What pkl keeps". */
public class PklLive {
  static long liveMb() {
    for (int i = 0; i < 3; i++) System.gc();
    var r = Runtime.getRuntime();
    return (r.totalMemory() - r.freeMemory()) >> 20;
  }

  /** The evaluation without `PklBuild`, so without `unpin.pkl`. */
  static String plain(Path ws) {
    var b = EvaluatorBuilder.preconfigured();
    b.applyFromProject(Project.loadFromPath(ws.resolve("PklProject")));
    b.setModuleCacheDir(Path.of(System.getenv("FH_PKL_CACHE_DIR")));
    try (var e = b.setOutputFormat(OutputFormat.JSON).build()) {
      return e.evaluateOutputText(ModuleSource.path(ws.resolve("site.pkl")));
    }
  }

  static void addOn(Path ws) {
    var r = fh.view.build.PklBuild.eval(new os.Path(ws), "site.pkl");
    if (r.isLeft()) throw new RuntimeException(r.toString());
  }

  public static void main(String[] a) throws Exception {
    var ws = Path.of(a[0]).toAbsolutePath();
    var plain = a.length > 1 && a[1].equals("plain");
    for (int i = 1; i <= 6; i++) {
      // An edit, or the eval cache answers.
      Files.writeString(ws.resolve("site.pkl"), "// " + System.nanoTime() + "\n", StandardOpenOption.APPEND);
      var t = System.nanoTime();
      if (plain) plain(ws); else addOn(ws);
      var ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t);
      System.out.printf("RESULT %s %d: %d ms, live %d MB%n", plain ? "plain" : "add-on", i, ms, liveMb());
    }
  }
}
