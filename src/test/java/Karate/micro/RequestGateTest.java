package Karate.micro;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RequestGateTest {

    /** 在 group 名下開一個執行緒跑 body。 */
    private static Thread in(String group, Runnable body) {
        Thread t = new Thread(() -> {
            if (group != null) RequestGate.join(group);
            try {
                body.run();
            } finally {
                RequestGate.leave();
            }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }

    private static void joinAll(List<Thread> threads) throws InterruptedException {
        for (Thread t : threads) {
            t.join(20_000);
            assertFalse(t.isAlive(), "卡住了：" + t);
        }
    }

    @Test
    void differentTargetsTakeTurns() throws Exception {
        Set<String> inside = ConcurrentHashMap.newKeySet();
        AtomicInteger overlaps = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (String g : List.of("gateway", "students", "courses"))
            for (int line = 0; line < 2; line++)          // 每個對象兩條線（A、B）
                threads.add(in(g, () -> {
                    for (int i = 0; i < 20; i++)
                        RequestGate.run(() -> {
                            inside.add(g);
                            if (inside.size() > 1) overlaps.incrementAndGet();
                            sleep(1);
                            inside.remove(g);   // 同一組的另一條線可能還在裡面，最後一個出去的才算
                        });
                }));
        joinAll(threads);
        assertEquals(0, overlaps.get(), "兩個對象的請求同時送了");
    }

    @Test
    void linesOfTheSameTargetStillRunTogether() throws Exception {
        CountDownLatch bothInside = new CountDownLatch(2);
        AtomicInteger together = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int line = 0; line < 2; line++)
            threads.add(in("students", () -> RequestGate.run(() -> {
                bothInside.countDown();
                try {
                    if (bothInside.await(5, TimeUnit.SECONDS)) together.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            })));
        joinAll(threads);
        assertEquals(2, together.get(), "同一個對象的 A、B 線原本就同時送，不排隊");
    }

    @Test
    void withoutATargetNothingQueues() throws Exception {
        CountDownLatch bothInside = new CountDownLatch(2);
        AtomicInteger together = new AtomicInteger();
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 2; i++)
            threads.add(in(null, () -> RequestGate.run(() -> {
                bothInside.countDown();
                try {
                    if (bothInside.await(5, TimeUnit.SECONDS)) together.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            })));
        joinAll(threads);
        assertEquals(2, together.get(), "單一 API、依序產生：和原本一樣不排隊");
    }

    @Test
    void nestedCallsAndChildThreadsDoNotBlockThemselves() throws Exception {
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch otherWaiting = new CountDownLatch(1);
        AtomicInteger finished = new AtomicInteger();
        Thread holder = in("students", () -> RequestGate.run(() -> {
            holding.countDown();
            try {
                otherWaiting.await(5, TimeUnit.SECONDS);
                sleep(100);                                    // 讓 courses 真的在等
                RequestGate.run(finished::incrementAndGet);    // 巢狀
                Thread child = new Thread(() -> RequestGate.run(finished::incrementAndGet));   // 區段裡開出來的執行緒
                child.start();
                child.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        holding.await(5, TimeUnit.SECONDS);
        Thread other = in("courses", () -> {
            otherWaiting.countDown();
            RequestGate.run(finished::incrementAndGet);
        });
        joinAll(List.of(holder, other));
        assertEquals(3, finished.get());
        assertTrue(RequestGate.waitedMillis("courses") >= 100, "courses 排隊等了 students");
    }

    @Test
    void aWaitingTargetIsNotStarvedByTheOtherLine() throws Exception {
        // students 的兩條線輪流送，courses 在等：students 不能一直接力佔住
        AtomicInteger coursesDone = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        long until = System.currentTimeMillis() + 3_000;
        for (int line = 0; line < 2; line++)
            threads.add(in("students", () -> {
                while (System.currentTimeMillis() < until && coursesDone.get() == 0)
                    RequestGate.run(() -> { started.countDown(); sleep(5); });
            }));
        started.await(5, TimeUnit.SECONDS);
        long start = System.currentTimeMillis();
        threads.add(in("courses", () -> RequestGate.run(coursesDone::incrementAndGet)));
        joinAll(threads);
        assertEquals(1, coursesDone.get());
        assertTrue(System.currentTimeMillis() - start < 2_000, "courses 等太久，被 students 一直佔住");
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
