package info.tongrenlu.push;

import org.junit.jupiter.api.Test;

import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 发布事件收集器测试：同一专辑不重复记，drain 后清空。
 */
class PublishEventCollectorTest {

    @Test
    void 同一专辑只记一次() {
        PublishEventCollector collector = new PublishEventCollector();
        AlbumPublishedEvent event = new AlbumPublishedEvent(1L, "专辑", "社团", null, 2L, new Date());

        collector.collect(event);
        collector.collect(event);

        assertThat(collector.pendingCount()).isEqualTo(1);
    }

    @Test
    void drain后缓冲区清空且可以再次收集() {
        PublishEventCollector collector = new PublishEventCollector();
        collector.collect(new AlbumPublishedEvent(1L, "专辑", "社团", null, 2L, new Date()));

        assertThat(collector.drain()).hasSize(1);
        assertThat(collector.pendingCount()).isZero();

        collector.collect(new AlbumPublishedEvent(1L, "专辑", "社团", null, 2L, new Date()));
        assertThat(collector.pendingCount()).isEqualTo(1);
    }
}
