package info.tongrenlu.www;

import info.tongrenlu.domain.SubscriberBean;
import info.tongrenlu.push.RsaKeyProtector;
import info.tongrenlu.push.SubscriberKeyCipher;
import info.tongrenlu.push.SubscriptionNotifier;
import info.tongrenlu.service.SubscriberService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 订阅接口：访客留下<b>自己的服务器酱 SendKey</b>，新专辑发布时我们直接推一条到他的设备。
 *
 * <ul>
 *   <li>{@code POST /api/subscribe}：提交 SendKey（立刻推一条确认消息，点里面的链接才生效）；</li>
 *   <li>{@code GET /api/subscribe/confirm?token=...}：确认订阅（推送里的链接）；</li>
 *   <li>{@code GET /api/subscribe/unsubscribe?token=...}：退订（每条通知推送里都带）；</li>
 *   <li>{@code GET /api/subscribe/status?token=...}：按令牌查订阅状态。</li>
 * </ul>
 *
 * <p>这是个<b>公开</b>接口（面向访客），所以做了三层防护：
 * SendKey 格式校验、按 IP 限流、推送能力未就绪时直接拒绝（不制造「订阅成功却永远收不到」的假象）。
 *
 * <p>另外：SendKey 是访客的凭证，服务端<b>只落密文</b>；推送正文由本站生成，
 * 访客不能自定义内容，服务器酱地址也只由 key 推导——本站不会变成往任意地址发消息的中继。
 */
@RestController
@RequestMapping("/api/subscribe")
@RequiredArgsConstructor
@Slf4j
public class ApiSubscriptionController {

    /** 同一 IP 每小时最多提交次数 */
    private static final int MAX_SUBMIT_PER_HOUR = 10;

    /** 同一 IP 每小时最多查询状态次数（防止拿这个接口枚举） */
    private static final int MAX_STATUS_PER_HOUR = 60;

    /** 计数窗口长度：1 小时 */
    private static final long RATE_WINDOW_MILLIS = 60L * 60L * 1000L;

    /** 提交限流：固定窗口，窗口过期自动重置 */
    private final IpRateLimiter submitLimiter = new IpRateLimiter(MAX_SUBMIT_PER_HOUR, RATE_WINDOW_MILLIS);

    /** 状态查询限流 */
    private final IpRateLimiter statusLimiter = new IpRateLimiter(MAX_STATUS_PER_HOUR, RATE_WINDOW_MILLIS);

    private final SubscriberService subscriberService;
    private final SubscriptionNotifier subscriptionNotifier;
    private final RsaKeyProtector rsaKeyProtector;

    /**
     * 订阅页要用的加密参数：公钥与算法。
     *
     * <p>浏览器拿到公钥后用 RSA 加密 SendKey 再提交，SendKey 不在链路上裸奔。
     * 没配私钥时 {@code rsa=false}，浏览器会<b>拒绝提交</b>（不发送明文）。
     */
    @GetMapping("/config")
    public ResponseEntity<Map<String, Object>> config() {
        Map<String, Object> body = new HashMap<>();
        boolean rsa = rsaKeyProtector.isEnabled();
        body.put("success", true);
        body.put("rsa", rsa);
        body.put("algorithm", "RSA-OAEP-SHA256");
        if (rsa) {
            body.put("publicKey", rsaKeyProtector.getPublicKeyBase64());
        }
        return ResponseEntity.ok(body);
    }

    /**
     * 提交订阅。
     */
    @PostMapping
    public ResponseEntity<Map<String, Object>> subscribe(@RequestBody(required = false) SubscribeRequest request,
                                                         HttpServletRequest httpRequest) {
        Map<String, Object> body = new HashMap<>();
        String payload = request == null ? null : request.sendKey();

        // 传输加密：服务端用私钥解开浏览器 RSA 加密过的 SendKey
        String trimmed;
        if (rsaKeyProtector.isEnabled()) {
            try {
                trimmed = rsaKeyProtector.decrypt(payload == null ? "" : payload).trim();
            } catch (IllegalArgumentException e) {
                // 不区分失败原因，避免做成 padding oracle
                body.put("success", false);
                body.put("message", "订阅请求无法解密，请刷新页面后重试");
                return ResponseEntity.badRequest().body(body);
            }
        } else {
            // 没配私钥时只应出现在开发环境；浏览器端此时会拒绝提交，不会真的发明文
            log.warn("未启用 RSA 传输加密，收到未加密的 SendKey（生产环境请配置私钥）");
            trimmed = payload == null ? "" : payload.trim();
        }

        if (!SubscriberKeyCipher.isValidKey(trimmed)) {
            body.put("success", false);
            body.put("message", "SendKey 格式不正确（应形如 sctp… 或 scx-…）");
            return ResponseEntity.badRequest().body(body);
        }

        if (!subscriptionNotifier.isPushAvailable()) {
            body.put("success", false);
            body.put("message", "推送服务暂未启用，暂时无法订阅");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(body);
        }

        if (!allowSubmit(httpRequest)) {
            body.put("success", false);
            body.put("message", "提交过于频繁，请稍后再试");
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(body);
        }

        SubscriberService.SubscribeResult result;
        try {
            result = subscriberService.subscribe(trimmed);
        } catch (IllegalArgumentException e) {
            body.put("success", false);
            body.put("message", e.getMessage());
            return ResponseEntity.badRequest().body(body);
        } catch (IllegalStateException e) {
            log.error("订阅登记失败: error={}", e.getMessage());
            body.put("success", false);
            body.put("message", "订阅失败，请稍后再试");
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(body);
        }

        if (result.alreadySubscribed()) {
            body.put("success", true);
            body.put("message", "这把 SendKey 已经订阅过了，不用重复订阅");
            return ResponseEntity.ok(body);
        }

        SubscriberBean subscriber = result.subscriber();
        boolean sent = subscriptionNotifier.sendConfirmPush(trimmed, subscriber.getToken());
        if (!sent) {
            // 推送失败多半是 SendKey 不对：如实告诉访客，别让他以为订阅成功了
            body.put("success", false);
            body.put("message", "确认消息推送失败，请检查 SendKey 是否正确、是否已开通服务器酱");
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(body);
        }
        body.put("success", true);
        body.put("message", "确认消息已推送，请点消息里的链接完成订阅");
        return ResponseEntity.ok(body);
    }

    /**
     * 确认订阅（推送里的链接）。
     */
    @GetMapping(value = "/confirm", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> confirm(@RequestParam(required = false) String token) {
        boolean confirmed = token != null && subscriberService.confirm(token);
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_HTML)
                .body(htmlPage(confirmed ? "订阅成功" : "这个链接无效或已经确认过了",
                        confirmed ? "之后有新专辑发布时，我们会直接推一条消息到你的设备。"
                                : "如果链接已失效，可以回到网站重新提交一次订阅。",
                        confirmed));
    }

    /**
     * 退订（通知推送里的链接）。
     */
    @GetMapping(value = "/unsubscribe", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> unsubscribe(@RequestParam(required = false) String token) {
        boolean done = token != null && subscriberService.unsubscribe(token);
        return ResponseEntity.ok()
                .contentType(MediaType.TEXT_HTML)
                .body(htmlPage(done ? "已退订" : "这个链接无效或本来就未订阅",
                        done ? "之后不会再收到新专辑通知。"
                                : "如果仍然收到消息，可以回到网站重新订阅，或联系维护者处理。",
                        !done));
    }

    /**
     * 查询订阅状态（按令牌）。
     */
    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> status(@RequestParam(required = false) String token,
                                                      HttpServletRequest httpRequest) {
        Map<String, Object> body = new HashMap<>();
        if (httpRequest != null && !statusLimiter.allow(httpRequest.getRemoteAddr())) {
            body.put("success", false);
            body.put("message", "查询过于频繁，请稍后再试");
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS).body(body);
        }
        Optional<SubscriberBean> found = subscriberService.findByToken(token);
        body.put("success", true);
        body.put("subscribed", found.isPresent()
                && SubscriberService.STATUS_ACTIVE.equals(found.get().getStatus()));
        body.put("pending", found.isPresent()
                && SubscriberService.STATUS_INACTIVE.equals(found.get().getStatus()));
        return ResponseEntity.ok(body);
    }

    /**
     * 按 IP 限流：一小时最多 10 次（窗口过期自动重置，不是「进程启动后累计 10 次」）。
     */
    private boolean allowSubmit(HttpServletRequest request) {
        if (request == null) {
            return true;
        }
        return submitLimiter.allow(request.getRemoteAddr());
    }

    /**
     * 确认 / 退订结果页（与站点同色系）。
     */
    private String htmlPage(String title, String message, boolean success) {
        String accent = success ? "#e94560" : "#9a9aa5";
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + title + " · 同人录</title>"
                + "<link rel=\"preconnect\" href=\"https://fonts.googleapis.com\">"
                + "<link href=\"https://fonts.googleapis.com/css2?family=Bebas+Neue&family=Noto+Sans+SC:wght@400;700;900&display=swap\" rel=\"stylesheet\">"
                + "<style>body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;"
                + "background:#0b0b10;color:#f4f3ef;font-family:'Noto Sans SC',system-ui,sans-serif}"
                + ".card{max-width:520px;padding:40px;text-align:center}"
                + "h1{font-family:'Bebas Neue',sans-serif;font-size:38px;letter-spacing:.04em;margin:0 0 12px;color:" + accent + "}"
                + "p{color:#9a9aa5;line-height:1.8;margin:0}"
                + "a{display:inline-block;margin-top:26px;padding:12px 26px;border:1px solid #2b2b36;color:#f4f3ef;"
                + "text-decoration:none;font-size:14px;letter-spacing:.06em;border-radius:2px}"
                + "a:hover{border-color:#e94560;color:#e94560}</style></head><body><div class=\"card\">"
                + "<h1>" + title + "</h1><p>" + message + "</p>"
                + "<a href=\"/tongrenlu/album.html\">进入音乐库</a></div></body></html>";
    }

    /**
     * 订阅请求体。
     *
     * @param sendKey 访客自己的服务器酱 SendKey
     */
    public record SubscribeRequest(String sendKey) {
    }
}
