package info.tongrenlu.push;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 「专辑发布」事件的收集器（进程内缓冲）。
 *
 * <p>发布动作发生在导入链路里，一天可能几十张；直接一发布一封邮件既吵又容易被邮件服务商判垃圾。
 * 所以这里只负责<b>收集</b>，真正发信由定时任务（汇总）来做。
 *
 * <p>同一专辑在一次汇总窗口内只记一次（去重），避免同一次导入里重复入库导致重复通知。
 */
@Component
@Slf4j
public class PublishEventCollector {

    private final Queue<AlbumPublishedEvent> buffer = new ConcurrentLinkedQueue<>();
    private final Set<Long> seen = ConcurrentHashMap.newKeySet();

    /**
     * 收集一个发布事件。
     */
    public void collect(AlbumPublishedEvent event) {
        if (event == null || event.articleId() == null) {
            return;
        }
        if (!seen.add(event.articleId())) {
            log.debug("专辑 {} 本轮已记录过发布事件，跳过重复通知", event.articleId());
            return;
        }
        buffer.add(event);
        log.info("记录专辑发布事件: id={}, title={}", event.articleId(), event.title());
    }

    /**
     * 取走并清空缓冲区（定时汇总时调用）。
     */
    public List<AlbumPublishedEvent> drain() {
        List<AlbumPublishedEvent> events = new ArrayList<>(buffer);
        buffer.clear();
        events.forEach(event -> seen.remove(event.articleId()));
        return events;
    }

    /**
     * 缓冲区里待发送的事件数。
     */
    public int pendingCount() {
        return buffer.size();
    }
}
