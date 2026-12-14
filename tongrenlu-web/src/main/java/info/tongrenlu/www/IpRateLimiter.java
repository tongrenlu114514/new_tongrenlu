package info.tongrenlu.www;

import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;

/**
 * 按 IP 的限流器（固定窗口，窗口过期自动重置）。
 *
 * <p>用于公开接口防滥用：同一个 IP 在一个窗口内最多提交 N 次，窗口过后自动恢复。
 * 计数只存在内存里（服务重启即清零），不做分布式共享——这个站点的单机部署够用，
 * 也不需要为此引入 Redis 之类的外部依赖。
 */
public class IpRateLimiter {

    /** 计数窗口内的最大次数 */
    private final int limit;

    /** 计数窗口长度（毫秒） */
    private final long windowMillis;

    /** 时钟（测试可注入假时钟） */
    private final LongSupplier clock;

    /** 每个 IP 的窗口计数 */
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    /** 清理过期窗口的节流计数 */
    private final AtomicInteger sweepCounter = new AtomicInteger();

    public IpRateLimiter(int limit, long windowMillis) {
        this(limit, windowMillis, System::currentTimeMillis);
    }

    public IpRateLimiter(int limit, long windowMillis, LongSupplier clock) {
        this.limit = limit;
        this.windowMillis = windowMillis;
        this.clock = clock;
    }

    /**
     * 判断某个 key（一般是 IP）当前是否还有额度。
     *
     * @param key 限流键；为空表示无法识别来源，直接放行
     * @return true 表示允许本次请求
     */
    public boolean allow(String key) {
        if (key == null || key.isBlank()) {
            return true;
        }
        long now = clock.getAsLong();
        Window window = windows.compute(key, (k, current) -> {
            if (current == null || now - current.start >= windowMillis) {
                return new Window(now);
            }
            current.count.incrementAndGet();
            return current;
        });
        sweepIfNeeded(now);
        return window.count.get() <= limit;
    }

    /** 清空计数（服务重启时天然清空，这里供测试使用）。 */
    public void reset() {
        windows.clear();
    }

    /** 当前记录的窗口数（供测试断言用）。 */
    int trackedKeys() {
        return windows.size();
    }

    /**
     * 偶尔清掉过期窗口，避免长期运行后 map 无限增长。
     */
    private void sweepIfNeeded(long now) {
        if (sweepCounter.incrementAndGet() % 256 != 0) {
            return;
        }
        Iterator<Map.Entry<String, Window>> it = windows.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Window> entry = it.next();
            if (now - entry.getValue().start > windowMillis * 2) {
                it.remove();
            }
        }
    }

    /**
     * 一个 IP 在当前窗口内的计数。
     */
    private static final class Window {
        /** 窗口开始时间 */
        private final long start;
        /** 窗口内计数 */
        private final AtomicInteger count = new AtomicInteger(1);

        private Window(long start) {
            this.start = start;
        }
    }
}
