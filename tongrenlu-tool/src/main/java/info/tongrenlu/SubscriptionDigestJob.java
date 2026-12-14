package info.tongrenlu;

import info.tongrenlu.push.AlbumPublishedEvent;
import info.tongrenlu.push.PublishEventCollector;
import info.tongrenlu.push.SubscriptionNotifier;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 订阅通知的汇总发送任务。
 *
 * <p>发布事件在导入链路里零散产生（一次导入可能带来几十张新专辑），
 * 这里按固定周期把它们汇总成<b>一封邮件 + 一条服务器酱推送</b>再发出去，
 * 避免一发布一封邮件把订阅者吵醒、也避免被邮件服务商判成群发。
 *
 * <p>周期由 {@code app.push.digest-interval-ms} 控制（默认 10 分钟）。
 * 缓冲在进程内存里：服务重启会丢掉尚未汇总的事件（重新发布时会补记）。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SubscriptionDigestJob {

    private final PublishEventCollector publishEventCollector;
    private final SubscriptionNotifier subscriptionNotifier;

    @Scheduled(fixedDelayString = "${app.push.digest-interval-ms:600000}",
            initialDelayString = "${app.push.digest-initial-delay-ms:60000}")
    public void flush() {
        List<AlbumPublishedEvent> events = publishEventCollector.drain();
        if (events.isEmpty()) {
            return;
        }
        log.info("订阅通知汇总：本次待发 {} 张专辑", events.size());
        try {
            subscriptionNotifier.notifyPublished(events);
        } catch (RuntimeException e) {
            log.error("订阅通知汇总发送失败: error={}", e.getMessage(), e);
        }
    }
}
