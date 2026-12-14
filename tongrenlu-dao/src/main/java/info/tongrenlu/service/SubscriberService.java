package info.tongrenlu.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import info.tongrenlu.domain.SubscriberBean;
import info.tongrenlu.mapper.SubscriberMapper;
import info.tongrenlu.push.SubscriberKeyCipher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.List;
import java.util.Optional;

/**
 * 订阅者服务：订阅、确认、退订、查询。
 *
 * <p>订阅者留下<b>自己的服务器酱 SendKey</b>，我们往他的设备推新专辑通知。
 *
 * <p>状态机：
 * <pre>
 *   无记录 ──subscribe──> 待确认('0') ──confirm(token)──> 订阅中('1')
 *                          ↑                                  │
 *                          └──unsubscribe(token)──> 已退订('0')─┘
 * </pre>
 *
 * <p>重复订阅是幂等的：同一把 key 重复提交只会重推一条确认消息，不会产生第二条记录，
 * 也不会把已订阅的打回待确认状态（否则等于反复骚扰同一个人）。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SubscriberService {

    /** 状态：订阅中 */
    public static final String STATUS_ACTIVE = "1";

    /** 状态：待确认 / 已退订 */
    public static final String STATUS_INACTIVE = "0";

    private static final SecureRandom RANDOM = new SecureRandom();

    private final SubscriberMapper subscriberMapper;
    private final SubscriberKeyCipher keyCipher;

    /**
     * 生成确认 / 退订令牌（32 位十六进制）。
     */
    public static String newToken() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    public Optional<SubscriberBean> findByToken(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        LambdaQueryWrapper<SubscriberBean> query = new LambdaQueryWrapper<>();
        query.eq(SubscriberBean::getToken, token.trim());
        List<SubscriberBean> list = subscriberMapper.selectList(query);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    /**
     * 按 SendKey 指纹查（指纹是确定性的 SHA-256，可当唯一键）。
     */
    public Optional<SubscriberBean> findByHash(String hash) {
        if (hash == null || hash.isBlank()) {
            return Optional.empty();
        }
        LambdaQueryWrapper<SubscriberBean> query = new LambdaQueryWrapper<>();
        query.eq(SubscriberBean::getKeyHash, hash.trim());
        List<SubscriberBean> list = subscriberMapper.selectList(query);
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    /**
     * 全部有效订阅者（发通知的对象）。
     */
    public List<SubscriberBean> listActive() {
        LambdaQueryWrapper<SubscriberBean> query = new LambdaQueryWrapper<>();
        query.eq(SubscriberBean::getStatus, STATUS_ACTIVE);
        return subscriberMapper.selectList(query);
    }

    public int countActive() {
        LambdaQueryWrapper<SubscriberBean> query = new LambdaQueryWrapper<>();
        query.eq(SubscriberBean::getStatus, STATUS_ACTIVE);
        return Math.toIntExact(subscriberMapper.selectCount(query));
    }

    /**
     * 提交订阅。
     *
     * <p>返回结果里带 {@code needConfirm}：为 true 表示需要推一条确认消息（首次订阅或重新确认）；
     * 为 false 表示这把 key 本来就已订阅（幂等，不再打扰）。
     *
     * @param rawKey 访客填的服务器酱 SendKey
     * @return 订阅记录与是否需要推确认消息
     */
    public SubscribeResult subscribe(String rawKey) {
        if (!keyCipher.isReady()) {
            throw new IllegalStateException("未配置订阅者 SendKey 加密密钥（SUBSCRIBER_KEY_SECRET）");
        }
        String key = rawKey == null ? "" : rawKey.trim();
        if (!SubscriberKeyCipher.isValidKey(key)) {
            throw new IllegalArgumentException("SendKey 格式不正确");
        }
        String hash = SubscriberKeyCipher.hash(key);
        Optional<SubscriberBean> existing = findByHash(hash);
        if (existing.isPresent() && STATUS_ACTIVE.equals(existing.get().getStatus())) {
            // 已经订阅：不改状态、不重复推确认消息
            return new SubscribeResult(existing.get(), false, true);
        }

        SubscriberBean bean = existing.orElseGet(SubscriberBean::new);
        bean.setKeyUid(SubscriberKeyCipher.uidOf(key));
        bean.setKeyHash(hash);
        bean.setKeyCipher(keyCipher.encrypt(key));
        bean.setKeyMask(SubscriberKeyCipher.mask(key));
        bean.setStatus(STATUS_INACTIVE);
        bean.setToken(newToken());
        if (bean.getId() == null) {
            subscriberMapper.insert(bean);
        } else {
            subscriberMapper.updateById(bean);
        }
        log.info("订阅请求已登记: key={}, uid={}", bean.getKeyMask(), bean.getKeyUid());
        return new SubscribeResult(bean, true, false);
    }

    /**
     * 确认订阅（访客点了推送里的确认链接）。
     *
     * @return true 表示本次调用把状态改成了订阅中；false 表示令牌不存在或已经订阅过
     */
    public boolean confirm(String token) {
        Optional<SubscriberBean> found = findByToken(token);
        if (found.isEmpty()) {
            log.warn("订阅确认失败：令牌不存在");
            return false;
        }
        SubscriberBean bean = found.get();
        if (STATUS_ACTIVE.equals(bean.getStatus())) {
            return false;
        }
        bean.setStatus(STATUS_ACTIVE);
        subscriberMapper.updateById(bean);
        log.info("订阅已确认: key={}, uid={}", bean.getKeyMask(), bean.getKeyUid());
        return true;
    }

    /**
     * 退订（通知推送里的退订链接）。
     *
     * @return true 表示本次调用把状态改成了已退订；false 表示令牌不存在或本来就未订阅
     */
    public boolean unsubscribe(String token) {
        Optional<SubscriberBean> found = findByToken(token);
        if (found.isEmpty()) {
            log.warn("退订失败：令牌不存在");
            return false;
        }
        SubscriberBean bean = found.get();
        if (!STATUS_ACTIVE.equals(bean.getStatus())) {
            return false;
        }
        bean.setStatus(STATUS_INACTIVE);
        subscriberMapper.updateById(bean);
        log.info("已退订: key={}, uid={}", bean.getKeyMask(), bean.getKeyUid());
        return true;
    }

    /**
     * 订阅结果。
     *
     * @param subscriber        订阅记录
     * @param needConfirm       是否需要推确认消息
     * @param alreadySubscribed 这把 key 是否本来就已经在订阅中
     */
    public record SubscribeResult(SubscriberBean subscriber, boolean needConfirm, boolean alreadySubscribed) {
    }
}
