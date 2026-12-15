package info.tongrenlu.push;

import info.tongrenlu.config.FoliaConfig;
import info.tongrenlu.domain.SubscriberBean;
import info.tongrenlu.service.SubscriberService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 订阅通知：新专辑发布后，把「新增了哪些专辑」推给订阅者（服务器酱），维护者自己也会收到一条。
 *
 * <p><b>失败不影响主流程</b>：推送发不出去、key 解不开，都只记日志，
 * 绝不能因为通知失败把专辑发布搞挂。
 *
 * <p>每条通知推送里都带<b>退订链接</b>（每个订阅者一个令牌），访客点一下即可退订。
 *
 * <p>专辑条目的链接指向 <b>Folia 播放器</b>（{@code {base}/?album={站内专辑ID}}），
 * 点一下直接听；末尾另有「进入音乐库」指向站内音乐库列表。
 *
 * <p>通知正文只由本站生成（访客不能自定义内容），推送地址也只由访客自己的 key 推导，
 * 所以本站不会变成「用别人的 key 往任意地址发消息」的中继。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class SubscriptionNotifier {

    private final SubscriberService subscriberService;
    private final ServerChanClient serverChanClient;
    private final SubscriberKeyCipher keyCipher;
    private final PushProperties properties;
    private final FoliaConfig foliaConfig;

    /**
     * 发送一批发布通知。
     *
     * @param events 本次发布的专辑
     * @return 实际推成功的订阅者数量
     */
    public int notifyPublished(List<AlbumPublishedEvent> events) {
        if (events == null || events.isEmpty()) {
            return 0;
        }
        if (!properties.isEnabled()) {
            log.info("推送功能未启用（app.push.enabled=false），跳过 {} 条发布通知", events.size());
            return 0;
        }

        String title = buildTitle(events.size());
        int pushed = 0;
        List<SubscriberBean> subscribers = subscriberService.listActive();
        if (subscribers.isEmpty()) {
            log.info("没有有效订阅者，本次只推送维护者（{} 张专辑）", events.size());
        }
        for (SubscriberBean subscriber : subscribers) {
            try {
                String key = keyCipher.decrypt(subscriber.getKeyCipher());
                // 正文带这个订阅者自己的退订链接
                boolean ok = serverChanClient.pushTo(key, title, buildDesp(events, subscriber.getToken()));
                if (ok) {
                    pushed++;
                }
            } catch (Exception e) {
                log.error("订阅推送失败: key={}, uid={}, error={}",
                        subscriber.getKeyMask(), subscriber.getKeyUid(), e.getMessage());
            }
        }

        // 维护者自己那条（用本站配置的 key 与端点）
        serverChanClient.push(title, buildDesp(events, null));
        log.info("发布通知完成：专辑 {} 张，推送订阅者 {} 人", events.size(), pushed);
        return pushed;
    }

    /**
     * 发送订阅确认消息（双确认的第一步）。
     *
     * <p>访客提交 SendKey 后立刻推一条带确认链接的消息，点链接才算订阅成功。
     *
     * @param key   访客的 SendKey
     * @param token 确认令牌
     * @return true 表示确认消息已送达服务器酱
     */
    public boolean sendConfirmPush(String key, String token) {
        if (!properties.isEnabled()) {
            log.info("推送功能未启用，跳过确认消息");
            return false;
        }
        String link = confirmLink(token);
        String title = "[东方同人录] 请确认订阅新专辑通知";
        String desp = "你好，\n\n"
                + "你刚刚在 东方同人录 提交了订阅新专辑通知的申请。\n\n"
                + "**点下面的链接确认订阅：**\n\n"
                + "[点此确认订阅](" + link + ")\n\n"
                + "（如果不是你本人的操作，忽略这条消息即可。）\n\n"
                + "—— 东方同人录";
        boolean ok = serverChanClient.pushTo(key, title, desp);
        if (ok) {
            log.info("订阅确认消息已推送");
        } else {
            log.error("订阅确认消息推送失败：请检查 SendKey 是否正确、是否已开通服务器酱");
        }
        return ok;
    }

    /**
     * 推送能力是否就绪：总开关打开 + 加密密钥已配置。
     */
    public boolean isPushAvailable() {
        return properties.isEnabled() && keyCipher.isReady();
    }

    private String buildTitle(int count) {
        return "[东方同人录] 新增 " + count + " 张专辑";
    }

    /**
     * 通知正文（Markdown）。{@code token} 为空表示推给维护者本人，不带退订链接。
     */
    private String buildDesp(List<AlbumPublishedEvent> events, String token) {
        StringBuilder sb = new StringBuilder();
        sb.append("**新增 ").append(events.size()).append(" 张专辑**\n\n");
        int limit = Math.max(1, properties.getMaxAlbumsPerNotice());
        int shown = 0;
        for (AlbumPublishedEvent event : events) {
            if (shown >= limit) {
                sb.append("\n…… 另外还有 ").append(events.size() - shown).append(" 张，去音乐库看全部");
                break;
            }
            shown++;
            sb.append("- [").append(event.title()).append("](").append(albumLink(event)).append(")");
            if (event.artist() != null && !event.artist().isBlank()) {
                sb.append(" — ").append(event.artist());
            }
            sb.append("\n");
        }
        sb.append("\n[进入音乐库](").append(siteUrl()).append("/album.html)");
        if (token != null && !token.isBlank()) {
            sb.append("\n\n---\n[不想再收通知？点此退订](").append(unsubscribeLink(token)).append(")");
        }
        return sb.toString();
    }

    /**
     * 专辑链接：点推送里的专辑名直接进 Folia 播放器（{base}/?album={站内专辑ID}）。
     *
     * <p>站内专辑 ID 缺失时（理论上不该发生）退回网易云页面，再不行就回音乐库列表。
     */
    private String albumLink(AlbumPublishedEvent event) {
        if (event.articleId() != null) {
            return foliaConfig.albumUrl(event.articleId());
        }
        if (event.cloudMusicId() != null) {
            return "https://music.163.com/album?id=" + event.cloudMusicId();
        }
        return siteUrl() + "/album.html";
    }

    private String siteUrl() {
        String base = properties.getSiteBaseUrl();
        return base == null ? "" : base.replaceAll("/+$", "");
    }

    private String confirmLink(String token) {
        return siteUrl() + "/api/subscribe/confirm?token=" + token;
    }

    private String unsubscribeLink(String token) {
        return siteUrl() + "/api/subscribe/unsubscribe?token=" + token;
    }
}
