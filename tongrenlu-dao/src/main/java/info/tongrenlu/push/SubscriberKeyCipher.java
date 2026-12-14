package info.tongrenlu.push;

import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 订阅者 SendKey 的加密与指纹工具。
 *
 * <p>访客把<b>自己的服务器酱 SendKey</b>交给本站订阅，这把 key 等于是访客的凭证：
 * 别人拿到就能往访客的设备上推消息。所以库里<b>只存密文</b>：
 *
 * <ul>
 *   <li>存储：{@code AES/GCM/NoPadding}，密钥 = {@code SHA-256(环境变量里的密钥)}，
 *       每次加密用新的随机 IV，密文格式为 {@code base64(iv || 密文 || tag)}；</li>
 *   <li>去重：用 {@code SHA-256(key)} 的十六进制指纹做唯一键——指纹是确定性的，
 *       才能做「重复订阅幂等」，而密文每次都不一样，不能拿来当唯一键；</li>
 *   <li>展示与日志：一律用掩码，不出现完整 key。</li>
 * </ul>
 *
 * <p>加密密钥由环境变量 {@code SUBSCRIBER_KEY_SECRET} 注入；没配（或短于 16 位）时
 * {@link #isReady()} 返回 false，订阅接口会直接拒绝——<b>绝不退化成明文存储</b>。
 */
@Component
public class SubscriberKeyCipher {

    /** SC3 主 Key：sctp + uid + t + 随机串 */
    private static final Pattern SC3_KEY = Pattern.compile("^sctp(\\d+)t[A-Za-z0-9]{8,}$");

    /** Max Key：scx-uid-随机串 */
    private static final Pattern MAX_KEY = Pattern.compile("^scx-(\\d+)-[A-Za-z0-9_-]{8,}$");

    /** GCM 的 IV 长度 */
    private static final int IV_LENGTH = 12;

    /** GCM 认证标签长度（位） */
    private static final int TAG_BITS = 128;

    /** 可用密钥的最短长度 */
    private static final int MIN_SECRET_LENGTH = 16;

    private final SecureRandom random = new SecureRandom();

    /** 派生的 AES 密钥（未配置时为 null） */
    private final byte[] secretKey;

    public SubscriberKeyCipher(PushProperties properties) {
        String secret = properties == null ? null : properties.getSubscriberKeySecret();
        if (secret == null || secret.trim().length() < MIN_SECRET_LENGTH) {
            this.secretKey = null;
        } else {
            this.secretKey = sha256(secret);
        }
    }

    /**
     * 加密能力是否就绪（密钥已配置）。
     */
    public boolean isReady() {
        return secretKey != null;
    }

    /**
     * 加密一把 SendKey。
     *
     * @return base64(iv || 密文 || tag)
     */
    public String encrypt(String plainKey) {
        if (!isReady()) {
            throw new IllegalStateException("未配置订阅者 SendKey 加密密钥（SUBSCRIBER_KEY_SECRET）");
        }
        try {
            byte[] iv = new byte[IV_LENGTH];
            random.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(secretKey, "AES"),
                    new GCMParameterSpec(TAG_BITS, iv));
            byte[] encrypted = cipher.doFinal(plainKey.getBytes(StandardCharsets.UTF_8));
            byte[] packed = new byte[iv.length + encrypted.length];
            System.arraycopy(iv, 0, packed, 0, iv.length);
            System.arraycopy(encrypted, 0, packed, iv.length, encrypted.length);
            return Base64.getEncoder().encodeToString(packed);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SendKey 加密失败: " + e.getMessage(), e);
        }
    }

    /**
     * 解密一把 SendKey。
     *
     * @throws IllegalStateException 密钥没配或密文不合法
     */
    public String decrypt(String cipherText) {
        if (!isReady()) {
            throw new IllegalStateException("未配置订阅者 SendKey 加密密钥（SUBSCRIBER_KEY_SECRET）");
        }
        if (cipherText == null || cipherText.isBlank()) {
            throw new IllegalStateException("密文为空");
        }
        try {
            byte[] packed = Base64.getDecoder().decode(cipherText.trim());
            if (packed.length <= IV_LENGTH) {
                throw new IllegalStateException("密文长度不合法");
            }
            byte[] iv = new byte[IV_LENGTH];
            System.arraycopy(packed, 0, iv, 0, IV_LENGTH);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(secretKey, "AES"),
                    new GCMParameterSpec(TAG_BITS, iv));
            byte[] plain = cipher.doFinal(packed, IV_LENGTH, packed.length - IV_LENGTH);
            return new String(plain, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalStateException("SendKey 解密失败: " + e.getMessage(), e);
        }
    }

    /**
     * SendKey 的 SHA-256 指纹（十六进制）：确定性，可当唯一键。
     */
    public static String hash(String plainKey) {
        return toHex(sha256(plainKey == null ? "" : plainKey.trim()));
    }

    /**
     * 掩码：只保留头尾少量字符，够用来分辨是哪一把 key，又不会泄露。
     */
    public static String mask(String plainKey) {
        if (plainKey == null) {
            return "***";
        }
        String key = plainKey.trim();
        if (key.length() <= 10) {
            return "***";
        }
        return key.substring(0, 6) + "***" + key.substring(key.length() - 4);
    }

    /**
     * 从 SendKey 里取账号 uid：{@code sctp<uid>t…} 或 {@code scx-<uid>-…}。
     *
     * @return uid，取不到返回空串
     */
    public static String uidOf(String plainKey) {
        if (plainKey == null) {
            return "";
        }
        String key = plainKey.trim();
        Matcher sc3 = SC3_KEY.matcher(key);
        if (sc3.matches()) {
            return sc3.group(1);
        }
        Matcher max = MAX_KEY.matcher(key);
        if (max.matches()) {
            return max.group(1);
        }
        return "";
    }

    /**
     * SendKey 格式是否合法（两代都认）。
     */
    public static boolean isValidKey(String plainKey) {
        if (plainKey == null) {
            return false;
        }
        String key = plainKey.trim();
        return SC3_KEY.matcher(key).matches() || MAX_KEY.matcher(key).matches();
    }

    private static byte[] sha256(String text) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }
}
