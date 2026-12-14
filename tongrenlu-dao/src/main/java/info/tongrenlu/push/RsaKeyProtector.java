package info.tongrenlu.push;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/**
 * 订阅者 SendKey 的<b>传输加密</b>（前端 ↔ 后端）。
 *
 * <p>站点目前跑在纯 HTTP 上，SendKey 明文提交会在链路上裸奔。这里让浏览器用<b>服务端公钥</b>
 * 做一次 RSA 加密，服务端用私钥解开：
 *
 * <pre>
 *   浏览器 ──RSA-OAEP(公钥)──> 密文 ──HTTPS/HTTP──> 服务端 ──RSA(私钥)──> 明文 SendKey
 * </pre>
 *
 * <p>要点：
 * <ul>
 *   <li>私钥只从环境变量 / 私钥文件读，<b>绝不进仓库</b>；公钥由私钥推导后经
 *       {@code GET /api/subscribe/config} 发给浏览器；</li>
 *   <li>明文 SendKey 拿到后立刻用 {@link SubscriberKeyCipher} 加密落库——传输加密与存储加密是两层；</li>
 *   <li>解密失败一律返回<b>同一个</b>错误（不区分填充错误与密钥错误），避免做成 padding oracle；</li>
 *   <li>浏览器端用纯 JS 实现（forge），因为 {@code crypto.subtle} 只在 HTTPS / localhost 这类
 *       安全上下文里才可用，而本站现在是 HTTP。</li>
 * </ul>
 */
@Component
@Slf4j
public class RsaKeyProtector {

    /** OAEP 主摘要与 MGF1 摘要都用 SHA-256（与浏览器端 forge 的 oaepHash=sha256 对齐） */
    private static final String DIGEST = "SHA-256";

    private final PrivateKey privateKey;
    private final String publicKeyBase64;

    public RsaKeyProtector(PushProperties properties) {
        String pem = resolvePem(properties);
        PrivateKey key = null;
        if (pem != null) {
            try {
                key = readPrivateKey(pem);
            } catch (Exception e) {
                log.error("RSA 私钥解析失败: error={}", e.getMessage());
            }
        }
        this.privateKey = key;
        this.publicKeyBase64 = key == null ? "" : encodePublicKey(key);
    }

    /**
     * 私钥来源：优先读文件，其次读内联 PEM。
     */
    private String resolvePem(PushProperties properties) {
        if (properties == null) {
            return null;
        }
        String file = properties.getRsaPrivateKeyFile();
        if (StringUtils.hasText(file)) {
            try {
                return Files.readString(Path.of(file.trim()), StandardCharsets.UTF_8);
            } catch (Exception e) {
                log.error("RSA 私钥文件读取失败: file={}, error={}", file, e.getMessage());
                return null;
            }
        }
        String inline = properties.getRsaPrivateKey();
        if (StringUtils.hasText(inline)) {
            // 环境变量里的多行 PEM 常写成字面量 \n
            return inline.replace("\\n", "\n");
        }
        return null;
    }

    /**
     * 传输加密是否启用（私钥已就绪）。
     */
    public boolean isEnabled() {
        return privateKey != null;
    }

    /**
     * 公钥（X.509 SubjectPublicKeyInfo 的 base64），发给浏览器。
     */
    public String getPublicKeyBase64() {
        return publicKeyBase64;
    }

    /**
     * 解密浏览器送来的密文。
     *
     * <p>先试 OAEP(SHA-256/MGF1-SHA256)，再试 PKCS#1 v1.5（兼容别的客户端实现）。
     * 两种都失败时抛<b>同一个</b>异常，不泄露失败原因。
     *
     * @param cipherBase64 base64 密文
     * @return 明文 SendKey
     */
    public String decrypt(String cipherBase64) {
        if (!isEnabled()) {
            throw new IllegalStateException("未配置 RSA 私钥，无法解密订阅请求");
        }
        if (!StringUtils.hasText(cipherBase64)) {
            throw new IllegalArgumentException("RSA 解密失败");
        }
        byte[] data;
        try {
            data = Base64.getDecoder().decode(cipherBase64.trim());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("RSA 解密失败");
        }

        byte[] plain = tryDecrypt(data, "OAEP");
        if (plain == null) {
            plain = tryDecrypt(data, "PKCS1");
        }
        if (plain == null) {
            throw new IllegalArgumentException("RSA 解密失败");
        }
        return new String(plain, StandardCharsets.UTF_8);
    }

    private byte[] tryDecrypt(byte[] data, String padding) {
        try {
            Cipher cipher = "OAEP".equals(padding)
                    ? Cipher.getInstance("RSA/ECB/OAEPPadding")
                    : Cipher.getInstance("RSA/ECB/PKCS1Padding");
            if ("OAEP".equals(padding)) {
                OAEPParameterSpec spec = new OAEPParameterSpec(DIGEST, "MGF1",
                        MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);
                cipher.init(Cipher.DECRYPT_MODE, privateKey, spec);
            } else {
                cipher.init(Cipher.DECRYPT_MODE, privateKey);
            }
            return cipher.doFinal(data);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 解析 PKCS#8 PEM 私钥。
     */
    private PrivateKey readPrivateKey(String pem) throws Exception {
        byte[] der = pemToDer(pem);
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
    }

    /**
     * 从私钥推导公钥并编码成 X.509 SPKI 的 base64。
     */
    private String encodePublicKey(PrivateKey key) {
        try {
            RSAPrivateCrtKey crt = (RSAPrivateCrtKey) key;
            java.security.PublicKey publicKey = KeyFactory.getInstance("RSA")
                    .generatePublic(new RSAPublicKeySpec(crt.getModulus(), crt.getPublicExponent()));
            return Base64.getEncoder().encodeToString(publicKey.getEncoded());
        } catch (Exception e) {
            throw new IllegalStateException("RSA 公钥推导失败: " + e.getMessage(), e);
        }
    }

    /**
     * PEM → DER（去掉头尾与换行）。
     */
    static byte[] pemToDer(String pem) {
        StringBuilder sb = new StringBuilder();
        for (String line : pem.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("-----")) {
                continue;
            }
            sb.append(trimmed);
        }
        return Base64.getDecoder().decode(sb.toString());
    }
}
