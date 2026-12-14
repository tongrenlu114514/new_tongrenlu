package info.tongrenlu.service;

import info.tongrenlu.domain.SubscriberBean;
import info.tongrenlu.mapper.SubscriberMapper;
import info.tongrenlu.push.PushProperties;
import info.tongrenlu.push.SubscriberKeyCipher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 订阅状态机测试（服务器酱渠道）：订阅 → 确认 → 退订，以及重复订阅的幂等行为。
 *
 * <p>重点：库里<b>不能出现明文 SendKey</b>。
 */
class SubscriberServiceTest {

    private static final String KEY = "sctp123456tAbCdEfGhIjKlMnOpQrSt";

    private SubscriberMapper mapper;
    private SubscriberService service;
    private AtomicReference<SubscriberBean> stored;

    @BeforeEach
    void setUp() {
        mapper = mock(SubscriberMapper.class);
        stored = new AtomicReference<>();
        when(mapper.selectList(any())).thenAnswer(inv -> stored.get() == null ? List.of() : List.of(stored.get()));
        when(mapper.insert(any(SubscriberBean.class))).thenAnswer(inv -> {
            SubscriberBean bean = inv.getArgument(0);
            bean.setId(1L);
            stored.set(bean);
            return 1;
        });
        when(mapper.updateById(any(SubscriberBean.class))).thenAnswer(inv -> {
            stored.set(inv.getArgument(0));
            return 1;
        });
        service = new SubscriberService(mapper, cipher("test-secret-key-0123456789"));
    }

    private SubscriberKeyCipher cipher(String secret) {
        PushProperties properties = new PushProperties();
        properties.setSubscriberKeySecret(secret);
        return new SubscriberKeyCipher(properties);
    }

    @Test
    void 首次订阅落一条待确认记录() {
        SubscriberService.SubscribeResult result = service.subscribe("  " + KEY + " ");

        assertThat(result.needConfirm()).isTrue();
        assertThat(result.alreadySubscribed()).isFalse();
        assertThat(result.subscriber().getStatus()).isEqualTo(SubscriberService.STATUS_INACTIVE);
        assertThat(result.subscriber().getToken()).isNotBlank();
        assertThat(result.subscriber().getKeyUid()).isEqualTo("123456");
        assertThat(result.subscriber().getKeyHash()).isNotBlank();
    }

    @Test
    void 库里存的是密文不是明文SendKey() {
        service.subscribe(KEY);

        SubscriberBean bean = stored.get();
        assertThat(bean.getKeyCipher()).isNotNull().doesNotContain(KEY);
        assertThat(bean.getKeyMask()).doesNotContain(KEY);
        // 掩码只留头尾
        assertThat(bean.getKeyMask()).startsWith("sctp12").endsWith("QrSt");
    }

    @Test
    void 已订阅的SendKey重复提交不重推确认消息() {
        service.subscribe(KEY);
        service.confirm(stored.get().getToken());

        SubscriberService.SubscribeResult again = service.subscribe(KEY);

        assertThat(again.needConfirm()).isFalse();
        assertThat(again.alreadySubscribed()).isTrue();
        assertThat(again.subscriber().getStatus()).isEqualTo(SubscriberService.STATUS_ACTIVE);
    }

    @Test
    void 确认后状态变成订阅中且只生效一次() {
        service.subscribe(KEY);
        String token = stored.get().getToken();

        assertThat(service.confirm(token)).isTrue();
        assertThat(stored.get().getStatus()).isEqualTo(SubscriberService.STATUS_ACTIVE);
        // 重复点确认链接不该报错，但也不该重复改状态
        assertThat(service.confirm(token)).isFalse();
    }

    @Test
    void 退订后不再收到通知() {
        service.subscribe(KEY);
        String token = stored.get().getToken();
        service.confirm(token);

        assertThat(service.unsubscribe(token)).isTrue();
        assertThat(stored.get().getStatus()).isEqualTo(SubscriberService.STATUS_INACTIVE);
        assertThat(service.unsubscribe(token)).isFalse();
    }

    @Test
    void 无效令牌不改变任何状态() {
        assertThat(service.confirm("not-a-token")).isFalse();
        assertThat(service.unsubscribe("not-a-token")).isFalse();
    }

    @Test
    void SendKey格式不合法直接拒绝() {
        assertThatThrownBy(() -> service.subscribe("not-a-key"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 没配加密密钥时拒绝订阅而不是存明文() {
        SubscriberService noSecret = new SubscriberService(mapper, cipher("short"));

        assertThatThrownBy(() -> noSecret.subscribe(KEY))
                .isInstanceOf(IllegalStateException.class);
        assertThat(stored.get()).isNull();
    }
}
