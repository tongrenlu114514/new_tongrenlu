package info.tongrenlu.push;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 推送 / 订阅相关配置（{@code app.push.*}）。
 *
 * <p>SendKey 只从环境变量注入（{@code SERVERCHAN_SENDKEY}），<b>不写进任何配置文件、不进 Git</b>。
 *
 * <p>服务器酱的 Key 有两代格式，这里都支持：
 * <ul>
 *   <li>{@code sctp<uid>t...}：Server酱³（SC3），走 {@code https://<uid>.push.ft07.com/send/{key}.send}；</li>
 *   <li>{@code scx-<uid>-...}：Server酱 Max，走 {@code https://<uid>.max.ft07.com/v1/send}。</li>
 * </ul>
 * 迁移到 Max 时只要把环境变量里的 Key 换成新的 {@code scx-}，代码不用改。
 */
@Component
@ConfigurationProperties(prefix = "app.push")
@Getter
@Setter
public class PushProperties {

    /** 总开关：关掉后既不收订阅也不发推送 */
    private boolean enabled = false;

    /** 站点对外地址（拼绝对链接用，推送里的链接必须是绝对地址） */
    private String siteBaseUrl = "";

    /** 单条通知最多列出的专辑数（超出的折叠成「还有 N 张」） */
    private int maxAlbumsPerNotice = 30;

    /** 服务器酱推送开关 */
    private boolean serverchanEnabled = false;

    /** 服务器酱 SendKey（环境变量注入，勿写入仓库） */
    private String serverchanSendkey = "";

    /** 服务器酱自定义端点（可选，支持 {key} 占位） */
    private String serverchanEndpoint = "";

    /**
     * 订阅者 SendKey 的加密密钥（环境变量注入，勿写入仓库）。
     *
     * <p>访客把自己的服务器酱 SendKey 交给本站订阅，这把 key 等于是访客的凭证，
     * 所以库里只存 AES-GCM 密文；解密用的密钥由 {@code SUBSCRIBER_KEY_SECRET} 注入。
     * 少于 16 位视为「未配置」，此时订阅接口会直接拒绝（不存明文）。
     */
    private String subscriberKeySecret = "";

    /**
     * 订阅者 SendKey 传输加密用的 RSA 私钥（内联 PEM，环境变量里可用 \n 表示换行）。
     *
     * <p>前端用它对应的公钥加密 SendKey 再提交，服务端解密。优先用 {@link #rsaPrivateKeyFile}。
     */
    private String rsaPrivateKey = "";

    /**
     * RSA 私钥文件路径（优先于内联私钥）。
     */
    private String rsaPrivateKeyFile = "";
}
