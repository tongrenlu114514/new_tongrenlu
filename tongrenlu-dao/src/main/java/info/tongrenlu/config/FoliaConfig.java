package info.tongrenlu.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

/**
 * Folia 播放器地址配置（{@code folia.base-url}）。
 *
 * <p>站点里所有「去播放器」的入口都走这一个地址：前端 `folia-player.js`、后端
 * {@code /api/music/folia-album-url}，以及订阅推送里的专辑链接。
 *
 * <p>Folia 的深链格式是 `{base}/?album={站内专辑ID}`：Folia 启动时读 query，
 * 切到 tongrenlu 数据源并直接落到那张专辑上。`album` 用的是**站内专辑 ID**
 * （m_article.id），不是网易云的专辑 ID——前端所有调用点传的都是同一个 ID。
 */
@Configuration
@Getter
@Setter
public class FoliaConfig {

    @Value("${folia.base-url:http://121.37.183.44/folia/}")
    private String baseUrl;

    /**
     * 专辑播放页地址。
     *
     * @param albumId 站内专辑 ID；为 null 时只给播放器首页
     */
    public String albumUrl(Long albumId) {
        String base = baseUrl == null ? "" : baseUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (albumId == null) {
            return base + "/";
        }
        return base + "/?album=" + albumId;
    }
}
