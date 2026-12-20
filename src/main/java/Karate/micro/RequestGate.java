package Karate.micro;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * 微服務平行產生時，送到受測系統的請求要排隊：同一時間只讓一個對象（gateway 或某個服務）送。
 * gateway 和各服務用同一份資料，兩個對象同時新增、刪除會互相干擾。
 *
 * <p>同一個對象裡的 A 線、B 線本來就會同時送，維持原樣（同一組可以同時進來）。
 * 對象用 {@link #join(String)} 標在執行緒上；之後從這個執行緒開出來的執行緒（A、B 線、Karate）都會帶著。
 * 沒有標的執行緒（單一 API、依序產生）不排隊，行為和原本一樣。
 *
 * <p>另一組在等的時候，正在送的這組不能再有新的請求插隊進來，等這組手上的請求送完就輪到別組，
 * 不會一直被同一組佔住。已經在排隊區段裡面的執行緒（和它在裡面開出來的執行緒）再呼叫時直接通過，不會自己卡住自己。
 */
public final class RequestGate {

    private static final InheritableThreadLocal<String> GROUP = new InheritableThreadLocal<>();
    /** 這個執行緒在排隊區段裡的層數；在區段裡開出來的執行緒共用同一個計數，算同一次。 */
    private static final InheritableThreadLocal<AtomicInteger> DEPTH = new InheritableThreadLocal<>() {
        @Override
        protected AtomicInteger initialValue() {
            return new AtomicInteger();
        }

        @Override
        protected AtomicInteger childValue(AtomicInteger parent) {
            return parent != null && parent.get() > 0 ? parent : new AtomicInteger();
        }
    };
    private static final Object LOCK = new Object();
    private static String owner;
    private static int holders;
    private static final Map<String, Integer> waiting = new HashMap<>();
    private static final Map<String, Long> waitedMillis = new HashMap<>();

    private RequestGate() {}

    /** 這個執行緒（和之後從它開出來的執行緒）的請求算在 group 名下排隊。 */
    public static void join(String group) {
        GROUP.set(group);
    }

    public static void leave() {
        GROUP.remove();
    }

    /** 排隊送：fn 裡面送出的請求不會和別組同時進行。 */
    public static <T> T call(Supplier<T> fn) {
        boolean entered = enter();
        try {
            return fn.get();
        } finally {
            if (entered) exit();
        }
    }

    public static void run(Runnable fn) {
        call(() -> { fn.run(); return null; });
    }

    /** 這一組排隊等了多久（毫秒），給 summary.json 記錄。 */
    public static long waitedMillis(String group) {
        synchronized (LOCK) {
            return waitedMillis.getOrDefault(group, 0L);
        }
    }

    public static void resetWaited(String group) {
        synchronized (LOCK) {
            waitedMillis.remove(group);
        }
    }

    private static boolean enter() {
        String g = GROUP.get();
        if (g == null) return false;
        AtomicInteger depth = DEPTH.get();
        for (int v = depth.get(); v > 0; v = depth.get())      // 已經在裡面了（巢狀，或在區段裡開出來的執行緒）
            if (depth.compareAndSet(v, v + 1)) return true;
        long start = System.currentTimeMillis();
        synchronized (LOCK) {
            waiting.merge(g, 1, Integer::sum);
            try {
                while (owner != null && (!owner.equals(g) || othersWaiting(g))) {
                    try {
                        LOCK.wait();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("排隊送請求時被中斷", e);
                    }
                }
            } finally {
                waiting.merge(g, -1, Integer::sum);
                if (waiting.get(g) == 0) waiting.remove(g);
            }
            owner = g;
            holders++;
            long waited = System.currentTimeMillis() - start;
            if (waited > 0) waitedMillis.merge(g, waited, Long::sum);
        }
        depth.set(1);
        return true;
    }

    private static void exit() {
        if (DEPTH.get().decrementAndGet() > 0) return;
        synchronized (LOCK) {
            if (--holders == 0) {
                owner = null;
                LOCK.notifyAll();
            }
        }
    }

    private static boolean othersWaiting(String g) {
        for (Map.Entry<String, Integer> w : waiting.entrySet())
            if (!w.getKey().equals(g) && w.getValue() > 0) return true;
        return false;
    }
}
