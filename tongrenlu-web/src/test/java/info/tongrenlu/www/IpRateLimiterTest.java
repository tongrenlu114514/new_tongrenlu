package info.tongrenlu.www;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 限流器测试：窗口内计数、窗口过期重置、互不影响。
 */
class IpRateLimiterTest {

    @Test
    void 窗口内超过上限就拒绝() {
        IpRateLimiter limiter = new IpRateLimiter(3, 60_000L);

        assertThat(limiter.allow("1.1.1.1")).isTrue();
        assertThat(limiter.allow("1.1.1.1")).isTrue();
        assertThat(limiter.allow("1.1.1.1")).isTrue();
        assertThat(limiter.allow("1.1.1.1")).isFalse();
    }

    @Test
    void 窗口过期后自动恢复额度() {
        AtomicLong now = new AtomicLong(1_000_000L);
        IpRateLimiter limiter = new IpRateLimiter(2, 3_600_000L, now::get);

        assertThat(limiter.allow("1.1.1.1")).isTrue();
        assertThat(limiter.allow("1.1.1.1")).isTrue();
        assertThat(limiter.allow("1.1.1.1")).isFalse();

        // 一小时后重新计数
        now.set(1_000_000L + 3_600_001L);
        assertThat(limiter.allow("1.1.1.1")).isTrue();
    }

    @Test
    void 不同来源互不影响() {
        IpRateLimiter limiter = new IpRateLimiter(1, 60_000L);

        assertThat(limiter.allow("1.1.1.1")).isTrue();
        assertThat(limiter.allow("2.2.2.2")).isTrue();
        assertThat(limiter.allow("1.1.1.1")).isFalse();
    }

    @Test
    void 认不出来源时放行() {
        IpRateLimiter limiter = new IpRateLimiter(1, 60_000L);

        assertThat(limiter.allow(null)).isTrue();
        assertThat(limiter.allow("  ")).isTrue();
    }
}
