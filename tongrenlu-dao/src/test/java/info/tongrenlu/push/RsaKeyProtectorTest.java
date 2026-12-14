package info.tongrenlu.push;

import org.junit.jupiter.api.Test;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 传输加密测试：浏览器端 RSA-OAEP 加密的密文能被服务端解回原文；
 * 失败时返回同一个错误（不泄露原因）。
 */
class RsaKeyProtectorTest {

    // 测试用的假 SendKey（形如 scx-<uid>-…），不要写进真实 key
    private static final String KEY = "scx-11656-AbCdEfGhIjKlMnOpQrSt";

    private KeyPair keyPair;

    private KeyPair keyPair() throws Exception {
        if (keyPair == null) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            keyPair = generator.generateKeyPair();
        }
        return keyPair;
    }

    private String privatePem() throws Exception {
        PrivateKey key = keyPair().getPrivate();
        String body = Base64.getEncoder().encodeToString(key.getEncoded());
        return "-----BEGIN PRIVATE KEY-----\n" + body + "\n-----END PRIVATE KEY-----\n";
    }

    private RsaKeyProtector protector() throws Exception {
        PushProperties properties = new PushProperties();
        properties.setRsaPrivateKey(privatePem());
        return new RsaKeyProtector(properties);
    }

    /** 与浏览器端 forge 的 RSA-OAEP(SHA-256 / MGF1-SHA-256) 对齐的加密。 */
    private String oaepEncrypt(String plain) throws Exception {
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        OAEPParameterSpec spec = new OAEPParameterSpec("SHA-256", "MGF1",
                MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);
        cipher.init(Cipher.ENCRYPT_MODE, keyPair().getPublic(), spec);
        return Base64.getEncoder().encodeToString(
                cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void OAEP密文能解回原文() throws Exception {
        RsaKeyProtector protector = protector();

        String cipherText = oaepEncrypt(KEY);

        assertThat(protector.isEnabled()).isTrue();
        assertThat(protector.decrypt(cipherText)).isEqualTo(KEY);
    }

    @Test
    void 兼容PKCS1v15的密文() throws Exception {
        Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
        cipher.init(Cipher.ENCRYPT_MODE, keyPair().getPublic());
        String cipherText = Base64.getEncoder().encodeToString(
                cipher.doFinal(KEY.getBytes(StandardCharsets.UTF_8)));

        assertThat(protector().decrypt(cipherText)).isEqualTo(KEY);
    }

    @Test
    void 解密失败时返回同一个错误不泄露原因() throws Exception {
        RsaKeyProtector protector = protector();

        assertThatThrownBy(() -> protector.decrypt("bm90LWEtY2lwaGVy"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("RSA 解密失败");
        assertThatThrownBy(() -> protector.decrypt("!!!not-base64!!!"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("RSA 解密失败");
        assertThatThrownBy(() -> protector.decrypt(""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("RSA 解密失败");
    }

    @Test
    void 没有私钥时不启用并直接报错() {
        RsaKeyProtector protector = new RsaKeyProtector(new PushProperties());

        assertThat(protector.isEnabled()).isFalse();
        assertThat(protector.getPublicKeyBase64()).isEmpty();
        assertThatThrownBy(() -> protector.decrypt("anything"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 公钥是X509SPKI的base64() throws Exception {
        RsaKeyProtector protector = protector();

        assertThat(protector.getPublicKeyBase64())
                .isEqualTo(Base64.getEncoder().encodeToString(keyPair().getPublic().getEncoded()));
    }

    @Test
    void 内联私钥里的字面量换行也能用() throws Exception {
        PushProperties properties = new PushProperties();
        properties.setRsaPrivateKey(privatePem().replace("\n", "\\n"));
        RsaKeyProtector protector = new RsaKeyProtector(properties);

        assertThat(protector.isEnabled()).isTrue();
        assertThat(protector.decrypt(oaepEncrypt(KEY))).isEqualTo(KEY);
    }

    @Test
    void 私钥文件优先于内联私钥() throws Exception {
        java.nio.file.Path file = java.nio.file.Files.createTempFile("rsa-test", ".pem");
        java.nio.file.Files.writeString(file, privatePem(), StandardCharsets.UTF_8);
        try {
            PushProperties properties = new PushProperties();
            properties.setRsaPrivateKey("-----BEGIN PRIVATE KEY-----\nbroken\n-----END PRIVATE KEY-----\n");
            properties.setRsaPrivateKeyFile(file.toString());
            RsaKeyProtector protector = new RsaKeyProtector(properties);

            assertThat(protector.isEnabled()).isTrue();
            assertThat(protector.decrypt(oaepEncrypt(KEY))).isEqualTo(KEY);
        } finally {
            java.nio.file.Files.deleteIfExists(file);
        }
    }
}
