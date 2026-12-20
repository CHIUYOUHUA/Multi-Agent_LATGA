package Karate.tools;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 讓主控台的 log 讀得懂：
 *   - A、B 線同時跑時，B 線的輸出先存起來，A 線結束後才印，兩條線不會交錯
 *   - Karate 執行時自己印的內容不顯示，由 KarateExecutor 整理後的摘要取代
 *   - 大量相同原因的訊息合併成一行
 * 要看逐列細節時加 -Dlatga.log.verbose=true。
 */
public final class LogRouter extends PrintStream {

    public static final boolean VERBOSE = Boolean.getBoolean("latga.log.verbose");

    private static final int MAX_REASON_LENGTH = 100;
    private static final Map<Thread, ByteArrayOutputStream> BUFFERS = new ConcurrentHashMap<>();
    /**
     * Karate 執行時不顯示它自己印的內容。靜音只算在開始執行 Karate 的那個執行緒和它開出來的執行緒（Karate 自己的）：
     * 微服務平行產生時，一個對象在跑 Karate，其他對象的 log 照常印。
     */
    private static final InheritableThreadLocal<java.util.concurrent.atomic.AtomicInteger> MUTED = new InheritableThreadLocal<>();
    private static LogRouter installed;

    private final PrintStream target;

    private LogRouter(PrintStream target, Charset charset) {
        super(target, true, charset);
        this.target = target;
    }

    private static synchronized void install() {
        if (installed != null && System.out == installed) return;
        String encoding = System.getProperty("stdout.encoding", System.getProperty("sun.stdout.encoding", ""));
        Charset charset = encoding.isEmpty() || !Charset.isSupported(encoding) ? Charset.defaultCharset() : Charset.forName(encoding);
        installed = new LogRouter(System.out, charset);
        System.setOut(installed);
    }

    /** 這個執行緒之後的輸出先存起來，等 releaseBuffers。 */
    public static void bufferCurrentThread() {
        install();
        BUFFERS.put(Thread.currentThread(), new ByteArrayOutputStream());
    }

    /** 印出存起來的內容，之後各執行緒恢復直接輸出。 */
    public static synchronized void releaseBuffers() {
        if (installed == null) return;
        synchronized (installed) {
            installed.target.flush();
            for (Thread t : new ArrayList<>(BUFFERS.keySet())) {
                ByteArrayOutputStream b = BUFFERS.remove(t);
                if (b != null) installed.target.write(b.toByteArray(), 0, b.size());
            }
            installed.target.flush();
        }
    }

    /** 不顯示 Karate 執行時直接印到主控台的內容。 */
    public static void mute() {
        install();
        java.util.concurrent.atomic.AtomicInteger m = MUTED.get();
        if (m == null) MUTED.set(m = new java.util.concurrent.atomic.AtomicInteger());
        m.incrementAndGet();
    }

    public static void unmute() {
        java.util.concurrent.atomic.AtomicInteger m = MUTED.get();
        if (m != null) m.updateAndGet(v -> Math.max(0, v - 1));
    }

    private static boolean muted() {
        java.util.concurrent.atomic.AtomicInteger m = MUTED.get();
        return m != null && m.get() > 0;
    }

    /**
     * 把「對象：原因」的訊息依原因合併成一行，避免同一個原因印幾百行。
     * @param messages 每個訊息用最後一個「：」分開對象和原因
     */
    public static void printGrouped(String prefix, List<String> messages) {
        Map<String, List<String>> groups = new LinkedHashMap<>();
        for (String m : messages) {
            int i = m.lastIndexOf('：');
            String reason = i < 0 ? m : m.substring(i + 1);
            groups.computeIfAbsent(shorten(reason, MAX_REASON_LENGTH), k -> new ArrayList<>()).add(i < 0 ? "" : m.substring(0, i));
        }
        for (Map.Entry<String, List<String>> g : groups.entrySet()) {
            System.out.println(prefix + g.getKey() + "（" + g.getValue().size() + " 項）");
            if (VERBOSE) g.getValue().forEach(item -> System.out.println(prefix + "  - " + shorten(item, MAX_REASON_LENGTH)));
        }
    }

    public static String shorten(String s, int max) {
        if (s == null) return "";
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() <= max ? one : one.substring(0, max) + "…";
    }

    @Override
    public synchronized void write(byte[] buf, int off, int len) {
        ByteArrayOutputStream b = BUFFERS.get(Thread.currentThread());
        if (b != null) b.write(buf, off, len);
        else if (!muted()) target.write(buf, off, len);
    }

    @Override
    public synchronized void write(int c) {
        ByteArrayOutputStream b = BUFFERS.get(Thread.currentThread());
        if (b != null) b.write(c);
        else if (!muted()) target.write(c);
    }

    @Override
    public void flush() {
        target.flush();
    }
}
