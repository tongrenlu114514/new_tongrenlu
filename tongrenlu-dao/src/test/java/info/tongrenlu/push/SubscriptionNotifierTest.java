package info.tongrenlu.push;

import info.tongrenlu.config.FoliaConfig;
import info.tongrenlu.domain.SubscriberBean;
import info.tongrenlu.service.SubscriberService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Date;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 通知服务测试（服务器酱渠道）：开关关闭时不发；没有订阅者时只推维护者；
 * 有订阅者时用订阅者自己的 key 推；单个订阅者失败不影响其它人。
 */
class SubscriptionNotifierTest {

    private static final List<AlbumPublishedEvent> EVENTS = List.of(
            new AlbumPublishedEvent(1L, "东方绯想天", "同人社团", "http://img/cover.jpg", 555L, new Date()));

    private static final String KEY = "sctp123456tAbCdEfGhIjKlMnOpQrSt";

    private FoliaConfig folia() {
        FoliaConfig config = new FoliaConfig();
        config.setBaseUrl("http://121.37.183.44/folia/");
        return config;
    }

    private SubscriberKeyCipher cipher() {
        return cipher("test-secret-key-0123456789");
    }

    private SubscriberKeyCipher cipher(String secret) {
        PushProperties properties = new PushProperties();
        properties.setSubscriberKeySecret(secret);
        return new SubscriberKeyCipher(properties);
    }

    private SubscriberBean subscriber(SubscriberKeyCipher cipher, String token) {
        SubscriberBean bean = new SubscriberBean();
        bean.setKeyCipher(cipher.encrypt(KEY));
        bean.setKeyMask(SubscriberKeyCipher.mask(KEY));
        bean.setKeyUid("123456");
        bean.setToken(token);
        bean.setStatus(SubscriberService.STATUS_ACTIVE);
        return bean;
    }

    @Test
    void 开关关闭时不发任何通知() {
        PushProperties properties = new PushProperties();
        properties.setEnabled(false);
        SubscriberService subscriberService = mock(SubscriberService.class);
        when(subscriberService.listActive()).thenReturn(List.of());
        ServerChanClient serverChanClient = mock(ServerChanClient.class);

        SubscriptionNotifier notifier = new SubscriptionNotifier(
                subscriberService, serverChanClient, cipher(), properties, folia());

        assertThat(notifier.notifyPublished(EVENTS)).isZero();
        verify(serverChanClient, never()).pushTo(anyString(), any(), any());
        verify(serverChanClient, never()).push(any(), any());
    }

    @Test
    void 没有订阅者时只推维护者() {
        PushProperties properties = new PushProperties();
        properties.setEnabled(true);
        SubscriberService subscriberService = mock(SubscriberService.class);
        when(subscriberService.listActive()).thenReturn(List.of());
        ServerChanClient serverChanClient = mock(ServerChanClient.class);
        when(serverChanClient.push(any(), any())).thenReturn(true);

        SubscriptionNotifier notifier = new SubscriptionNotifier(
                subscriberService, serverChanClient, cipher(), properties, folia());

        int pushed = notifier.notifyPublished(EVENTS);

        assertThat(pushed).isZero();
        verify(serverChanClient).push(any(), any());
        verify(serverChanClient, never()).pushTo(anyString(), any(), any());
    }

    @Test
    void 有订阅者时用订阅者自己的key推送() {
        PushProperties properties = new PushProperties();
        properties.setEnabled(true);
        SubscriberKeyCipher cipher = cipher();
        SubscriberService subscriberService = mock(SubscriberService.class);
        when(subscriberService.listActive()).thenReturn(List.of(subscriber(cipher, "token-123")));
        ServerChanClient serverChanClient = mock(ServerChanClient.class);
        when(serverChanClient.pushTo(anyString(), any(), any())).thenReturn(true);

        SubscriptionNotifier notifier = new SubscriptionNotifier(
                subscriberService, serverChanClient, cipher, properties, folia());

        assertThat(notifier.notifyPublished(EVENTS)).isEqualTo(1);
        verify(serverChanClient).pushTo(eq(KEY), any(), any());
        // 维护者自己那条照发
        verify(serverChanClient).push(any(), any());
    }

    @Test
    void 通知正文带这个订阅者自己的退订链接() {
        PushProperties properties = new PushProperties();
        properties.setEnabled(true);
        SubscriberKeyCipher cipher = cipher();
        SubscriberService subscriberService = mock(SubscriberService.class);
        when(subscriberService.listActive()).thenReturn(List.of(subscriber(cipher, "token-123")));
        ServerChanClient serverChanClient = mock(ServerChanClient.class);
        when(serverChanClient.pushTo(anyString(), any(), any())).thenReturn(true);

        SubscriptionNotifier notifier = new SubscriptionNotifier(
                subscriberService, serverChanClient, cipher, properties, folia());
        notifier.notifyPublished(EVENTS);

        ArgumentCaptor<String> desp = ArgumentCaptor.forClass(String.class);
        verify(serverChanClient).pushTo(eq(KEY), any(), desp.capture());
        assertThat(desp.getValue()).contains("/api/subscribe/unsubscribe?token=token-123");
        assertThat(desp.getValue()).contains("东方绯想天");
    }

    @Test
    void 专辑链接指向Folia播放器() {
        PushProperties properties = new PushProperties();
        properties.setEnabled(true);
        SubscriberKeyCipher cipher = cipher();
        SubscriberService subscriberService = mock(SubscriberService.class);
        when(subscriberService.listActive()).thenReturn(List.of(subscriber(cipher, "token-123")));
        ServerChanClient serverChanClient = mock(ServerChanClient.class);
        when(serverChanClient.pushTo(anyString(), any(), any())).thenReturn(true);

        SubscriptionNotifier notifier = new SubscriptionNotifier(
                subscriberService, serverChanClient, cipher, properties, folia());
        notifier.notifyPublished(EVENTS);

        ArgumentCaptor<String> desp = ArgumentCaptor.forClass(String.class);
        verify(serverChanClient).pushTo(eq(KEY), any(), desp.capture());
        // 点专辑名直接进 Folia 播放器（站内专辑 ID = 1），不再指向网易云页面
        assertThat(desp.getValue()).contains("http://121.37.183.44/folia/?album=1");
        assertThat(desp.getValue()).doesNotContain("music.163.com");
    }

    @Test
    void 某个订阅者解密失败不影响其它订阅者() {
        PushProperties properties = new PushProperties();
        properties.setEnabled(true);
        SubscriberKeyCipher cipher = cipher();
        SubscriberBean broken = new SubscriberBean();
        broken.setKeyCipher("not-a-valid-cipher");
        broken.setKeyMask("sctp12***QrSt");
        broken.setToken("token-bad");

        SubscriberService subscriberService = mock(SubscriberService.class);
        when(subscriberService.listActive()).thenReturn(List.of(broken, subscriber(cipher, "token-ok")));
        ServerChanClient serverChanClient = mock(ServerChanClient.class);
        when(serverChanClient.pushTo(anyString(), any(), any())).thenReturn(true);

        SubscriptionNotifier notifier = new SubscriptionNotifier(
                subscriberService, serverChanClient, cipher, properties, folia());

        assertThatCode(() -> notifier.notifyPublished(EVENTS)).doesNotThrowAnyException();
        assertThat(notifier.notifyPublished(EVENTS)).isEqualTo(1);
    }

    @Test
    void 推送能力是否就绪取决于总开关与加密密钥() {
        PushProperties properties = new PushProperties();
        properties.setEnabled(true);
        SubscriberService subscriberService = mock(SubscriberService.class);
        ServerChanClient serverChanClient = mock(ServerChanClient.class);

        assertThat(new SubscriptionNotifier(subscriberService, serverChanClient, cipher(), properties, folia())
                .isPushAvailable()).isTrue();

        properties.setEnabled(false);
        assertThat(new SubscriptionNotifier(subscriberService, serverChanClient, cipher(), properties, folia())
                .isPushAvailable()).isFalse();

        PushProperties noSecret = new PushProperties();
        noSecret.setEnabled(true);
        assertThat(new SubscriptionNotifier(subscriberService, serverChanClient, cipher("short"), noSecret, folia())
                .isPushAvailable()).isFalse();
    }
}
