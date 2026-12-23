package com.southgrid.demx.agent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 显式采集调度器（W1.6）。
 *
 * <p>把主机、每个 DB 的每个指标族拆成独立“调度槽”（slot），由独立的调度线程按周期提交到
 * 按组隔离的有界线程池：
 * <ul>
 *   <li>主机族固定 1 线程；每个 DB 一个独立线程池（默认 2 线程 + 有界队列），不同 DB 互不串行；</li>
 *   <li>同一槽上一次执行未完时再次到期 → 跳过（skippedCount++、写日志），不会重叠执行、不会重复写样本；</li>
 *   <li>池/队列满 → 拒绝并记 skipped/queueRejected，不阻塞调度线程；</li>
 *   <li>周期 0 的槽只在 {@link #triggerNow(String)} / {@link #triggerGroup(String)} 时执行一次（collect.now）；</li>
 *   <li>全部线程为 daemon；{@link #close()} 会 shutdownNow 所有调度线程与工作池并等待退出，
 *       不依赖 JDBC 阻塞能被中断（慢连接由 JDBC connect/socket/query 超时兜底）。</li>
 * </ul>
 * 健康度（{@link #health()}）暴露运行中、跳过、排队拒绝、最近耗时、连续失败等可观测字段。
 */
public final class CollectionScheduler implements AutoCloseable {
    /** 单个调度槽的采集任务；抛异常时由调度器记录 error 并回调 listener.onError（由调用方生成 ERROR 样本）。 */
    public interface Task {
        List<AgentSample> collect() throws Exception;
    }

    /** 调度结果回调（在工作线程调用；实现必须线程安全且快速，不得阻塞/执行 JDBC）。 */
    public interface Listener {
        void onSamples(String slotKey, List<AgentSample> samples);

        default void onError(String slotKey, Throwable error) {
        }

        default void onSkipped(String slotKey, String reason) {
        }
    }

    /** 槽配置：key 如 HOST / DB:12:db.stat；group 如 HOST / DB:12（同组共享有界线程池）。 */
    public static final class SlotSpec {
        private final String key;
        private final String group;
        private final long periodMs;
        private final Task task;

        public SlotSpec(String key, String group, long periodMs, Task task) {
            if (key == null || key.isBlank() || group == null || group.isBlank() || task == null || periodMs < 0) {
                throw new IllegalArgumentException("invalid slot spec");
            }
            this.key = key;
            this.group = group;
            this.periodMs = periodMs;
            this.task = task;
        }

        public String key() {
            return key;
        }

        public String group() {
            return group;
        }

        public long periodMs() {
            return periodMs;
        }

        public Task task() {
            return task;
        }
    }

    /** 槽健康度快照（线程安全只读副本）。 */
    public static final class SlotHealth {
        public final String key;
        public final String group;
        public final long periodMs;
        public final boolean running;
        public final long nextDueAt;
        public final long lastStartAt;
        public final long lastFinishAt;
        public final long lastDurationMs;
        public final long lastSuccessAt;
        public final int runCount;
        public final int successCount;
        public final int errorCount;
        public final int consecutiveFailures;
        public final int skippedCount;
        public final int queueRejectedCount;
        public final String lastOutcome;
        public final String lastError;

        SlotHealth(Slot s) {
            this.key = s.key;
            this.group = s.group;
            this.periodMs = s.periodMs;
            this.running = s.running;
            this.nextDueAt = s.nextDueAt;
            this.lastStartAt = s.lastStartAt;
            this.lastFinishAt = s.lastFinishAt;
            this.lastDurationMs = s.lastDurationMs;
            this.lastSuccessAt = s.lastSuccessAt;
            this.runCount = s.runCount;
            this.successCount = s.successCount;
            this.errorCount = s.errorCount;
            this.consecutiveFailures = s.consecutiveFailures;
            this.skippedCount = s.skippedCount;
            this.queueRejectedCount = s.queueRejectedCount;
            this.lastOutcome = s.lastOutcome;
            this.lastError = s.lastError;
        }

        @Override
        public String toString() {
            return key + "{periodMs=" + periodMs + ",running=" + running + ",runs=" + runCount + ",ok=" + successCount
                + ",err=" + errorCount + ",skipped=" + skippedCount + ",queueRejected=" + queueRejectedCount
                + ",lastDurationMs=" + lastDurationMs + ",lastOutcome=" + lastOutcome + "}";
        }
    }

    private static final class Slot {
        final String key;
        volatile String group;
        volatile long periodMs;
        volatile Task task;
        volatile long nextDueAt;
        volatile boolean running;
        volatile long lastStartAt = -1;
        volatile long lastFinishAt = -1;
        volatile long lastDurationMs = -1;
        volatile long lastSuccessAt = -1;
        volatile int runCount;
        volatile int successCount;
        volatile int errorCount;
        volatile int consecutiveFailures;
        volatile int skippedCount;
        volatile int queueRejectedCount;
        volatile String lastOutcome = "NEVER";
        volatile String lastError;

        Slot(SlotSpec spec) {
            this.key = spec.key();
            this.group = spec.group();
            this.periodMs = spec.periodMs();
            this.task = spec.task();
        }

        Slot(SlotSpec spec, Slot old) {
            this(spec);
            if (old != null) {
                this.nextDueAt = old.nextDueAt;
                this.lastStartAt = old.lastStartAt;
                this.lastFinishAt = old.lastFinishAt;
                this.lastDurationMs = old.lastDurationMs;
                this.lastSuccessAt = old.lastSuccessAt;
                this.runCount = old.runCount;
                this.successCount = old.successCount;
                this.errorCount = old.errorCount;
                this.consecutiveFailures = old.consecutiveFailures;
                this.skippedCount = old.skippedCount;
                this.queueRejectedCount = old.queueRejectedCount;
                this.lastOutcome = old.lastOutcome;
                this.lastError = old.lastError;
                this.running = old.running;
            }
        }
    }

    private final Listener listener;
    private final int perDbThreads;
    private final int perDbQueue;
    private final long tickMs;
    private final Object lock = new Object();
    private final Map<String, ThreadPoolExecutor> executors = new LinkedHashMap<>();
    private Map<String, Slot> slots = new LinkedHashMap<>();
    private ScheduledExecutorService dispatcher;
    private boolean started;
    private boolean closed;

    public CollectionScheduler(Listener listener) {
        this(listener, 2, 32, 50);
    }

    public CollectionScheduler(Listener listener, int perDbThreads, int perDbQueue, long tickMs) {
        if (listener == null) {
            throw new IllegalArgumentException("listener is required");
        }
        this.listener = listener;
        this.perDbThreads = Math.max(1, perDbThreads);
        this.perDbQueue = Math.max(2, perDbQueue);
        this.tickMs = Math.max(10, tickMs);
    }

    /** 用新的槽集合替换配置；同 key 槽保留健康度/下一次到期时间（周期不变时），新槽立即到期。 */
    public void setSlots(Collection<SlotSpec> specs) {
        long now = System.currentTimeMillis();
        Set<String> groups = new HashSet<>();
        synchronized (lock) {
            Map<String, Slot> next = new LinkedHashMap<>();
            if (specs != null) {
                for (SlotSpec spec : specs) {
                    groups.add(spec.group());
                    Slot old = slots.get(spec.key());
                    if (old != null && old.running) {
                        // 在途任务尚未结束：沿用同一 Slot 对象，只替换下次要用的任务/周期/组，
                        // 避免出现新旧两个任务同时执行同一槽位或在跑标志失配。
                        long newPeriod = spec.periodMs();
                        old.periodMs = newPeriod;
                        old.task = spec.task();
                        old.group = spec.group();
                        // R4.2：在途槽的 periodMs 变化时必须按新周期重算 nextDueAt，periodMs<=0 视为停用；
                        // 否则旧到期时间会把新周期/停用状态拖到下一次到期之后才生效。
                        if (newPeriod <= 0) {
                            old.nextDueAt = Long.MAX_VALUE;
                        } else {
                            old.nextDueAt = old.lastStartAt >= 0
                                ? Math.max(now, old.lastStartAt + newPeriod) : now;
                        }
                        next.put(spec.key(), old);
                        continue;
                    }
                    Slot slot = new Slot(spec, old);
                    if (old == null) {
                        slot.nextDueAt = spec.periodMs() > 0 ? now : Long.MAX_VALUE;
                    } else if (old.periodMs == spec.periodMs()) {
                        // 同周期：保留原到期时间与是否在途；新注册的 lastStartAt<0 时立即到期
                        if (old.lastStartAt < 0 && old.nextDueAt > now) {
                            slot.nextDueAt = spec.periodMs() > 0 ? now : Long.MAX_VALUE;
                        }
                    } else if (spec.periodMs() <= 0) {
                        slot.nextDueAt = Long.MAX_VALUE;
                    } else {
                        slot.nextDueAt = old.lastStartAt >= 0 ? Math.max(now, old.lastStartAt + spec.periodMs()) : now;
                    }
                    next.put(spec.key(), slot);
                }
            }
            slots = next;
            Iterator<Map.Entry<String, ThreadPoolExecutor>> it = executors.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, ThreadPoolExecutor> e = it.next();
                if (!groups.contains(e.getKey())) {
                    // 已被移除的 DB 线程池：允许在途任务自然结束，池空闲后回收；close 会强制 shutdownNow。
                    e.getValue().shutdown();
                    it.remove();
                }
            }
        }
    }

    public void start() {
        synchronized (lock) {
            if (started || closed) {
                return;
            }
            started = true;
            dispatcher = Executors.newSingleThreadScheduledExecutor(daemonFactory("demx-collect-dispatch"));
            dispatcher.scheduleWithFixedDelay(this::safeDispatch, tickMs, tickMs, TimeUnit.MILLISECONDS);
        }
    }

    /** 让指定槽立即到期（下一次 dispatch tick 执行）；返回是否找到该槽。 */
    public boolean triggerNow(String key) {
        synchronized (lock) {
            Slot s = slots.get(key);
            if (s == null) {
                return false;
            }
            s.nextDueAt = Math.min(s.nextDueAt, System.currentTimeMillis());
            return true;
        }
    }

    /** 让一个组的全部槽立即到期；返回触发的槽数。 */
    public int triggerGroup(String group) {
        long now = System.currentTimeMillis();
        int n = 0;
        synchronized (lock) {
            for (Slot s : slots.values()) {
                if (s.group.equals(group)) {
                    s.nextDueAt = Math.min(s.nextDueAt, now);
                    n++;
                }
            }
        }
        return n;
    }

    /** 所有槽 key（含周期 0 的手动槽）。 */
    public List<String> slotKeys() {
        synchronized (lock) {
            return new ArrayList<>(slots.keySet());
        }
    }

    public Map<String, SlotHealth> health() {
        synchronized (lock) {
            Map<String, SlotHealth> out = new LinkedHashMap<>();
            for (Slot s : slots.values()) {
                out.put(s.key, new SlotHealth(s));
            }
            return out;
        }
    }

    /** 是否所有槽都已空闲（无在途/排队任务）；测试与优雅停机用。 */
    public boolean isIdle() {
        synchronized (lock) {
            for (Slot s : slots.values()) {
                if (s.running) {
                    return false;
                }
            }
            return true;
        }
    }

    public boolean awaitIdle(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(0, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            if (isIdle()) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return isIdle();
    }

    private void safeDispatch() {
        try {
            dispatch();
        } catch (Throwable t) {
            Log.error("Collection dispatcher error", t);
        }
    }

    private void dispatch() {
        long now = System.currentTimeMillis();
        List<Slot> due = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        synchronized (lock) {
            if (closed) {
                return;
            }
            for (Slot s : slots.values()) {
                if (s.nextDueAt > now) {
                    continue;
                }
                if (s.running) {
                    s.skippedCount++;
                    s.lastOutcome = "SKIPPED_BUSY";
                    s.nextDueAt = s.periodMs > 0 ? now + s.periodMs : Long.MAX_VALUE;
                    skipped.add(s.key);
                    Log.warn("Collection skipped (previous run still in progress): slot=" + s.key
                        + " runningMs=" + (now - s.lastStartAt) + " skipped=" + s.skippedCount);
                    continue;
                }
                s.running = true;
                s.runCount++;
                s.lastStartAt = now;
                s.nextDueAt = s.periodMs > 0 ? now + s.periodMs : Long.MAX_VALUE;
                due.add(s);
            }
        }
        for (String key : skipped) {
            try {
                listener.onSkipped(key, "still_running");
            } catch (Throwable t) {
                Log.error("Collection onSkipped listener failed: slot=" + key, t);
            }
        }
        for (Slot s : due) {
            submit(s);
        }
    }

    private void submit(Slot s) {
        try {
            ThreadPoolExecutor ex = executorFor(s.group);
            if (ex == null) {
                // R4.2：executorFor 在持锁后发现已关闭会返回 null（并发 close 的竞争窗口）。
                // 放弃提交并把在途标志归位，不再在已关闭的调度器上创建新线程池。
                s.running = false;
                s.lastOutcome = "CLOSED";
                return;
            }
            ex.execute(() -> runSlot(s));
        } catch (RejectedExecutionException e) {
            s.running = false;
            s.queueRejectedCount++;
            s.skippedCount++;
            s.lastOutcome = "QUEUE_REJECTED";
            s.lastError = "executor queue full for group " + s.group;
            s.nextDueAt = s.periodMs > 0 ? System.currentTimeMillis() + s.periodMs : Long.MAX_VALUE;
            Log.warn("Collection skipped (queue full): slot=" + s.key + " group=" + s.group
                + " queueRejected=" + s.queueRejectedCount);
            try {
                listener.onSkipped(s.key, "queue_rejected");
            } catch (Throwable t) {
                Log.error("Collection onSkipped listener failed: slot=" + s.key, t);
            }
        }
    }

    private void runSlot(Slot s) {
        long startNanos = System.nanoTime();
        try {
            List<AgentSample> samples = s.task.collect();
            if (samples == null) {
                samples = List.of();
            }
            try {
                listener.onSamples(s.key, samples);
            } catch (Throwable t) {
                Log.error("Collection onSamples listener failed: slot=" + s.key, t);
                throw t;
            }
            s.successCount++;
            s.consecutiveFailures = 0;
            s.lastSuccessAt = System.currentTimeMillis();
            s.lastError = null;
            s.lastOutcome = "OK";
        } catch (Throwable t) {
            s.errorCount++;
            s.consecutiveFailures++;
            s.lastOutcome = "ERROR";
            s.lastError = DbCollector.describe(t);
            Log.error("Collection slot failed: slot=" + s.key, t);
            try {
                listener.onError(s.key, t);
            } catch (Throwable le) {
                Log.error("Collection onError listener failed: slot=" + s.key, le);
            }
        } finally {
            s.lastFinishAt = System.currentTimeMillis();
            s.lastDurationMs = Math.max(0, (System.nanoTime() - startNanos) / 1_000_000L);
            s.running = false;
        }
    }

    private ThreadPoolExecutor executorFor(String group) {
        synchronized (lock) {
            if (closed) {
                return null;
            }
            ThreadPoolExecutor ex = executors.get(group);
            if (ex != null) {
                return ex;
            }
            int threads;
            int queue;
            String name;
            if ("HOST".equals(group)) {
                threads = 1;
                queue = 8;
                name = "demx-collect-host";
            } else if (group.startsWith("DB:")) {
                threads = perDbThreads;
                queue = perDbQueue;
                name = "demx-collect-db-" + group.substring(3).replaceAll("[^A-Za-z0-9_-]", "_");
            } else {
                threads = 1;
                queue = 16;
                name = "demx-collect-" + group.replaceAll("[^A-Za-z0-9_-]", "_");
            }
            ex = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(queue),
                daemonFactory(name), new ThreadPoolExecutor.AbortPolicy());
            ex.allowCoreThreadTimeOut(true);
            executors.put(group, ex);
            return ex;
        }
    }

    private static ThreadFactory daemonFactory(String prefix) {
        AtomicInteger seq = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + "-" + seq.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
    }

    /** 停止调度并回收线程池；不无限等待被 JDBC 卡住的 daemon 工作线程。可重复调用。 */
    @Override
    public void close() {
        ScheduledExecutorService d;
        List<ThreadPoolExecutor> pools;
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            d = dispatcher;
            dispatcher = null;
            pools = new ArrayList<>(executors.values());
            executors.clear();
        }
        if (d != null) {
            d.shutdownNow();
            awaitQuietly(d, 1000);
        }
        for (ThreadPoolExecutor p : pools) {
            p.shutdownNow();
        }
        long deadline = System.currentTimeMillis() + 1000;
        for (ThreadPoolExecutor p : pools) {
            long remain = deadline - System.currentTimeMillis();
            if (remain <= 0) {
                break;
            }
            try {
                p.awaitTermination(remain, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static void awaitQuietly(java.util.concurrent.ExecutorService ex, long ms) {
        try {
            ex.awaitTermination(ms, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
