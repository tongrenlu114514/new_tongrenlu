package info.tongrenlu.push;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * SendKey 加密器测试：密文可解、每次密文不同、指纹确定、没配密钥时拒绝加密。
 */
class SubscriberKeyCipherTest {

    private static final String KEY = "sctp123456tAbCdEfGhIjKlMnOpQrSt";
    private static final String SECRET = "test-secret-key-0123456789";

    private SubscriberKeyCipher cipher(String secret) {
        PushProperties properties = new PushProperties();
        properties.setSubscriberKeySecret(secret);
        return new SubscriberKeyCipher(properties);
    }

    @Test
    void 加密后能解回原文() {
        SubscriberKeyCipher cipher = cipher(SECRET);

        String encrypted = cipher.encrypt(KEY);

        assertThat(encrypted).doesNotContain(KEY);
        assertThat(cipher.decrypt(encrypted)).isEqualTo(KEY);
    }

    @Test
    void 每次加密的密文不同但指纹相同() {
        SubscriberKeyCipher cipher = cipher(SECRET);

        String a = cipher.encrypt(KEY);
        String b = cipher.encrypt(KEY);

        assertThat(a).isNotEqualTo(b);
        assertThat(SubscriberKeyCipher.hash(KEY)).isEqualTo(SubscriberKeyCipher.hash(KEY));
        assertThat(SubscriberKeyCipher.hash(KEY)).hasSize(64);
    }

    @Test
    void 换个密钥就解不开了() {
        String encrypted = cipher(SECRET).encrypt(KEY);

        assertThatThrownBy(() -> cipher("another-secret-key-0123456789").decrypt(encrypted))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 没配够长的密钥就拒绝加密() {
        SubscriberKeyCipher cipher = cipher("short");

        assertThat(cipher.isReady()).isFalse();
        assertThatThrownBy(() -> cipher.encrypt(KEY))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 掩码不泄露完整key() {
        String masked = SubscriberKeyCipher.mask(KEY);

        assertThat(masked).doesNotContain(KEY);
        assertThat(masked).startsWith("sctp12").endsWith("QrSt");
    }

    @Test
    void 两代SendKey都能识别uid() {
        assertThat(SubscriberKeyCipher.uidOf("sctp123456tAbCdEfGhIjKlMnOpQrSt")).isEqualTo("123456");
        assertThat(SubscriberKeyCipher.uidOf("scx-11656-AbCdEfGhIjKlMnOpQrSt")).isEqualTo("11656");
        assertThat(SubscriberKeyCipher.uidOf("garbage")).isEmpty();
    }

    @Test
    void 格式校验只认两代SendKey() {
        assertThat(SubscriberKeyCipher.isValidKey("sctp123456tAbCdEfGhIjKlMnOpQrSt")).isTrue();
        assertThat(SubscriberKeyCipher.isValidKey("scx-11656-AbCdEfGhIjKlMnOpQrSt")).isTrue();
        assertThat(SubscriberKeyCipher.isValidKey("user@example.com")).isFalse();
        assertThat(SubscriberKeyCipher.isValidKey("sctp123456t")).isFalse();
        assertThat(SubscriberKeyCipher.isValidKey(null)).isFalse();
    }
}
