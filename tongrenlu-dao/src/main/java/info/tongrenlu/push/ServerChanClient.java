package info.tongrenlu.push;

import cn.hutool.core.io.IORuntimeException;
import cn.hutool.http.HttpException;
import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 服务器酱（Server酱³ / Server酱 Max）推送客户端。
 *
 * <p><b>安全口径</b>：SendKey 只从环境变量注入（{@code SERVERCHAN_SENDKEY}），
 * 不写进任何配置文件、不进 Git；日志里<b>永远不出现完整 Key</b>，只记域名与返回码。
 *
 * <p>两代 Key 都支持，迁移时只换环境变量、不改代码：
 * <ul>
 *   <li>{@code sctp<uid>t...} → SC3：POST {@code https://<uid>.push.ft07.com/send/<key>.send}，
 *       表单参数 {@code text}（标题）+ {@code desp}（正文）；</li>
 *   <li>{@code scx-<uid>-...} → Max：POST {@code https://<uid>.max.ft07.com/v1/send}，
 *       请求头 {@code Authorization: Bearer <key>}，JSON 体 {@code title} / {@code desp}。</li>
 * </ul>
 *
 * <p>两类推送：
 * <ul>
 *   <li>{@link #push(String, String)}：推给<b>本站自己</b>（维护者），用配置的 key 与端点；</li>
 *   <li>{@link #pushTo(String, String, String)}：推给<b>订阅者</b>，用订阅者自己的 key，
 *       端点<b>只由 key 推导</b>——绝不使用本站配置的端点，否则会推错人。</li>
 * </ul>
 */
@Component
@Slf4j
public class ServerChanClient {

    /** SC3 主 Key：sctp + uid + t + 随机串 */
    private static final Pattern SC3_KEY = Pattern.compile("^sctp(\\d+)t");

    /** Max Key：scx-uid-随机串 */
    private static final Pattern MAX_KEY = Pattern.compile("^scx-(\\d+)-");

    private static final int TIMEOUT_MS = 15_000;

    private final PushProperties properties;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public ServerChanClient(PushProperties properties) {
        this.properties = properties;
    }

    /**
     * 推送模式。
     */
    public enum Mode {
        /** Server酱³（SC3）兼容接口 */
        SC3,
        /** Server酱 Max 新版接口 */
        MAX,
        /** 自定义端点（按 SC3 表单格式发） */
        CUSTOM
    }

    /**
     * 解析出的推送入口。
     *
     * @param url  推送地址（含 Key，属于敏感信息，禁止整体写进日志）
     * @param mode 模式
     * @param host 域名（可安全记录）
     */
    public record Endpoint(String url, Mode mode, String host) {
    }

    /**
     * 按 Key 格式推导推送地址。
     *
     * @param key    SendKey
     * @param custom 自定义端点（支持 {@code {key}} 占位）
     * @throws IllegalArgumentException Key 格式无法识别
     */
    public static Endpoint resolveEndpoint(String key, String custom) {
        String trimmedKey = key == null ? "" : key.trim();
        if (StringUtils.hasText(custom)) {
            String url = custom.trim().contains("{key}") ? custom.trim().replace("{key}", trimmedKey) : custom.trim();
            return customEndpoint(url, trimmedKey);
        }
        if (trimmedKey.isEmpty()) {
            throw new IllegalArgumentException("未配置服务器酱 SendKey");
        }
        Matcher sc3 = SC3_KEY.matcher(trimmedKey);
        if (sc3.find()) {
            String host = sc3.group(1) + ".push.ft07.com";
            return new Endpoint("https://" + host + "/send/" + trimmedKey + ".send", Mode.SC3, host);
        }
        Matcher max = MAX_KEY.matcher(trimmedKey);
        if (max.find()) {
            String host = max.group(1) + ".max.ft07.com";
            return new Endpoint("https://" + host + "/v1/send", Mode.MAX, host);
        }
        throw new IllegalArgumentException("无法识别的 SendKey 格式（支持 sctp… / scx-…）");
    }

    /**
     * 自定义端点：按域名判断该用哪一代接口。
     *
     * <ul>
     *   <li>{@code *.max.ft07.com} → Max 方式：请求头 {@code Authorization: Bearer <key>} + JSON 体，
     *       路径没写全时自动补成 {@code /v1/send}；</li>
     *   <li>{@code *.push.ft07.com} → SC3 方式：表单参数，路径没写全时自动补成 {@code /send/<key>.send}；</li>
     *   <li>其它域名 → 仍按 SC3 表单方式发（老行为）。</li>
     * </ul>
     */
    private static Endpoint customEndpoint(String url, String key) {
        String host = hostOf(url);
        String lower = host.toLowerCase();
        if (lower.endsWith(".max.ft07.com")) {
            return new Endpoint(ensurePath(url, "/v1/send"), Mode.MAX, host);
        }
        if (lower.endsWith(".push.ft07.com")) {
            return new Endpoint(ensurePath(url, "/send/" + key + ".send"), Mode.SC3, host);
        }
        return new Endpoint(url, Mode.CUSTOM, host);
    }

    /**
     * 地址没带路径时补上默认路径（已经带了就不动）。
     */
    private static String ensurePath(String url, String path) {
        String trimmed = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        try {
            String current = java.net.URI.create(trimmed).getPath();
            if (current == null || current.isEmpty() || current.equals("/")) {
                return trimmed + path;
            }
        } catch (Exception e) {
            // 地址解析不了就按原样用
        }
        return trimmed;
    }

    /**
     * 推一条消息给<b>本站自己</b>（维护者），用配置的 key 与端点。
     *
     * @param title 标题
     * @param desp  正文（支持 Markdown）
     * @return true 表示服务器酱受理成功
     */
    public boolean push(String title, String desp) {
        if (!properties.isServerchanEnabled()) {
            log.info("服务器酱推送未启用，跳过");
            return false;
        }
        String key = properties.getServerchanSendkey();
        if (!StringUtils.hasText(key)) {
            log.warn("未配置服务器酱 SendKey（环境变量 SERVERCHAN_SENDKEY），跳过推送");
            return false;
        }
        Endpoint endpoint;
        try {
            endpoint = resolveEndpoint(key, properties.getServerchanEndpoint());
        } catch (IllegalArgumentException e) {
            log.error("服务器酱推送失败：{}", e.getMessage());
            return false;
        }
        return doPush(key, endpoint, title, desp);
    }

    /**
     * 推一条消息给<b>订阅者</b>：用订阅者自己的 key。
     *
     * <p>端点只由 key 推导（{@code sctp…} → SC3 专属域名，{@code scx-…} → Max 专属域名），
     * <b>不使用本站配置的端点</b>——本站端点属于维护者的账号，用在订阅者身上就推错人了。
     *
     * @param key   订阅者的 SendKey
     * @param title 标题
     * @param desp  正文（支持 Markdown）
     * @return true 表示服务器酱受理成功
     */
    public boolean pushTo(String key, String title, String desp) {
        if (!StringUtils.hasText(key)) {
            log.warn("订阅推送跳过：SendKey 为空");
            return false;
        }
        Endpoint endpoint;
        try {
            endpoint = resolveEndpoint(key, "");
        } catch (IllegalArgumentException e) {
            log.error("订阅推送跳过：SendKey 格式无法识别");
            return false;
        }
        return doPush(key, endpoint, title, desp);
    }

    /**
     * 实际发送。
     */
    private boolean doPush(String key, Endpoint endpoint, String title, String desp) {
        try {
            HttpRequest request = HttpRequest.post(endpoint.url())
                    .setConnectionTimeout(TIMEOUT_MS)
                    .setReadTimeout(TIMEOUT_MS)
                    .header("User-Agent", "Mozilla/5.0");
            if (endpoint.mode() == Mode.MAX) {
                request.header("Authorization", "Bearer " + key);
                request.body(objectMapper.writeValueAsString(
                        java.util.Map.of("title", title, "desp", desp)));
            } else {
                request.form("text", title);
                request.form("desp", desp);
            }
            try (HttpResponse response = request.execute()) {
                String body = response.body();
                boolean ok = response.getStatus() == 200 && isSuccess(body);
                if (ok) {
                    log.info("服务器酱推送成功: host={}, title={}", endpoint.host(), title);
                } else {
                    log.error("服务器酱推送失败: host={}, http={}, body={}",
                            endpoint.host(), response.getStatus(), maskSecrets(abbreviate(body)));
                }
                return ok;
            }
        } catch (IORuntimeException | HttpException e) {
            // 异常信息里可能带完整 URL（SC3 的 URL 里含 Key），必须掩码后再记
            log.error("服务器酱推送请求失败: host={}, error={}", endpoint.host(), maskSecrets(e.getMessage()));
            return false;
        } catch (Exception e) {
            log.error("服务器酱推送异常: host={}, error={}", endpoint.host(), maskSecrets(e.getMessage()), e);
            return false;
        }
    }

    /**
     * 服务器酱返回体判定。
     *
     * <p><b>两代返回体形状不一样</b>：SC3 是 {@code {"code":0,"message":"SUCCESS"}}，
     * 而 Max 是 {@code {"pushid":"120409","message_id":"120409"}}——<b>根本没有 code 字段</b>。
     * 只认 {@code code==0} 会把成功的推送记成失败，所以两种形状都要认。
     */
    boolean isSuccess(String body) {
        if (!StringUtils.hasText(body)) {
            return false;
        }
        try {
            JsonNode node = objectMapper.readTree(body);
            JsonNode code = node.get("code");
            if (code != null) {
                return code.asInt(-1) == 0;
            }
            // Max 的成功返回体没有 code，靠 pushid / message_id 判定
            return hasText(node.get("pushid")) || hasText(node.get("message_id"));
        } catch (Exception e) {
            log.warn("服务器酱返回体无法解析: {}", maskSecrets(abbreviate(body)));
            return false;
        }
    }

    private static boolean hasText(JsonNode node) {
        return node != null && !node.isNull() && !node.asText("").isBlank();
    }

    private static String hostOf(String url) {
        try {
            java.net.URI uri = java.net.URI.create(url);
            return uri.getHost() == null ? "" : uri.getHost();
        } catch (Exception e) {
            return "";
        }
    }

    private static String abbreviate(String text) {
        if (text == null) {
            return "";
        }
        String trimmed = text.length() > 200 ? text.substring(0, 200) + "..." : text;
        return maskSecrets(trimmed);
    }

    /**
     * 把文本里的 SendKey 换成掩码，防止进日志。
     */
    private static String maskSecrets(String text) {
        if (text == null) {
            return "";
        }
        return text.replaceAll("sctp[0-9A-Za-z]+", "sctp***").replaceAll("scx-[0-9A-Za-z-]+", "scx-***");
    }
}
