import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Does a collector give a build's committed heap back by itself, with no
 * explicit GC? Holds a build-sized transient live, drops it to the live set,
 * then sits idle.
 *
 * No build integration: a single-file program.
 *
 *   java -Xms64M -Xmx512M -XX:ActiveProcessorCount=4 -XX:+UseSerialGC \
 *     scripts/memory/heap-return.java
 *   … -XX:+UseG1GC [ -XX:G1PeriodicGCInterval=10000 ]
 *   … -XX:+UseShenandoahGC [ -XX:ShenandoahGCMode=generational ]
 *
 * Knobs: -Dlive=60 -Dburst=120 -Didle=90 -Dbusy=20 (MB and seconds).
 * Prints one reading per 5 s and a RESULT line; the RESULT lines across
 * collectors are the table in docs/plan-memory-runtime.md §2.
 */
public final class HeapReturn {

  static final int LiveMb = Integer.getInteger("live", 60);
  static final int BurstMb = Integer.getInteger("burst", 120);
  static final int IdleSeconds = Integer.getInteger("idle", 90);
  static final int BusySeconds = Integer.getInteger("busy", 20);

  static volatile Object sink;
  static long gcMs0;
  static long gcCount0;

  public static void main(String[] a) throws Exception {
    gcMs0 = gcMillis();
    gcCount0 = gcCount();
    System.out.printf("collector=%s live=%dM burst=%dM idle=%ds busy=%ds%n",
        gcName(), LiveMb, BurstMb, IdleSeconds, BusySeconds);
    System.out.printf("%8s %9s %9s %9s %7s %7s%n",
        "t", "used", "committed", "rss", "gcN", "gcMs");
    row("start");

    // A build holds its whole transient at once — the parsed model, the eval
    // result, the templates — until the last of it is installed.
    java.util.List<byte[]> build = new java.util.ArrayList<>();
    for (int i = 0; i < BurstMb; i++) build.add(new byte[1 << 20]);
    row("burst");
    java.util.List<byte[]> live = new java.util.ArrayList<>(build.subList(0, LiveMb));
    build = null;
    row("dropped");

    for (int s = 1; s <= IdleSeconds; s++) {
      Thread.sleep(1000);
      if (s % 5 == 0) row("idle+" + s);
    }

    // Light steady traffic, all garbage: the reason a collector would run a
    // cycle at all while nothing else happens.
    for (int s = 1; s <= BusySeconds; s++) {
      long until = System.currentTimeMillis() + 1000;
      while (System.currentTimeMillis() < until) {
        sink = new byte[64 * 1024];
        Thread.sleep(30);
      }
      if (s % 5 == 0) row("busy+" + s);
    }
    row("end");
    System.out.printf("RESULT %s: committed=%dM rss=%dM gc=%d/%dms live=%dM%n",
        gcName(), committedMb(), rssMb(), gcCount() - gcCount0,
        gcMillis() - gcMs0, live.size());
  }

  static void row(String t) {
    Runtime rt = Runtime.getRuntime();
    System.out.printf("%8s %8dM %8dM %8dM %7d %7d%n", t,
        (rt.totalMemory() - rt.freeMemory()) >> 20, rt.totalMemory() >> 20,
        rssMb(), gcCount() - gcCount0, gcMillis() - gcMs0);
  }

  static long committedMb() {
    return Runtime.getRuntime().totalMemory() >> 20;
  }

  static long rssMb() {
    try {
      for (String line : Files.readAllLines(Path.of("/proc/self/status"))) {
        if (line.startsWith("VmRSS:")) {
          return Long.parseLong(line.split("\\s+")[1]) * 1024 >> 20;
        }
      }
    } catch (Exception ignored) {
    }
    return -1;
  }

  static String gcName() {
    for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
      if (!gc.getName().contains("Pauses")) return gc.getName();
    }
    return "?";
  }

  static long gcCount() {
    long n = 0;
    for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
      n += gc.getCollectionCount();
    }
    return n;
  }

  static long gcMillis() {
    long n = 0;
    for (GarbageCollectorMXBean gc : ManagementFactory.getGarbageCollectorMXBeans()) {
      n += gc.getCollectionTime();
    }
    return n;
  }
}
