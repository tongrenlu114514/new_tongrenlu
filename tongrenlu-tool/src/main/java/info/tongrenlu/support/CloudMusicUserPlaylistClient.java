package info.tongrenlu.support;

import cn.hutool.core.io.IORuntimeException;
import cn.hutool.http.HttpException;
import cn.hutool.http.HttpResponse;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 网易云「用户歌单列表」客户端（自建 NeteaseCloudMusicApi，基址见 {@code app.cloud-music-api.base}）。
 *
 * <p>用途：每日定时检查「最近 24 小时内更新过的歌单」，挑出需要重新导入的歌单。
 *
 * <p><b>时间戳口径（关键）</b>：网易云歌单有三个时间字段 ——
 * {@code updateTime}（歌单本身最后修改时间）、{@code trackUpdateTime}（曲目最后变动时间）、
 * {@code trackNumberUpdateTime}（曲目数量最后变动时间）。
 * 维护者往既有歌单里<b>加曲</b>时只刷新 {@code trackUpdateTime}，
 * {@code updateTime} 可以长期不更新（实测同一批歌单：{@code trackUpdateTime} 命中 42 个，
 * {@code updateTime} 命中 0 个）。所以判断「哪个歌单更新了」必须取三个时间戳的<b>最大值</b>；
 * 只看 {@code updateTime} 会永远漏掉加曲的歌单。
 *
 * <p>HTTP 超时由 {@link CloudMusicHttpClient} 统一控制；拉取失败时抛
 * {@link CloudMusicRequestException}（可重试的临时故障），由调用方决定是否放弃本轮。
 */
@Component
@Slf4j
public class CloudMusicUserPlaylistClient {

    /** 每页拉取的歌单数 */
    public static final int PAGE_SIZE = 100;

    /** 最大翻页数：上游 {@code more=true} 但数据不落地时的保险丝 */
    public static final int MAX_PAGES = 50;

    private final String base;
    private final CloudMusicHttpClient httpClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public CloudMusicUserPlaylistClient(@Value("${app.cloud-music-api.base:http://127.0.0.1:3000}") String base) {
        this.base = normalizeBase(base);
        this.httpClient = new CloudMusicHttpClient();
    }

    /**
     * 拉取该用户的全部歌单（自动翻页、按 id 去重、保持上游顺序）。
     *
     * @param uid 网易云用户 ID
     * @return 歌单列表（上游没有歌单时返回空列表）
     * @throws CloudMusicRequestException 上游请求失败或超时
     */
    public List<UserPlaylist> fetchAllPlaylists(long uid) {
        Map<Long, UserPlaylist> byId = new LinkedHashMap<>();
        int offset = 0;
        for (int page = 0; page < MAX_PAGES; page++) {
            String url = base + "/user/playlist?uid=" + uid + "&limit=" + PAGE_SIZE + "&offset=" + offset;
            String json = requestBody(url);
            UserPlaylistPage pageData = parsePage(json);
            if (pageData == null || pageData.getPlaylist() == null || pageData.getPlaylist().isEmpty()) {
                break;
            }
            for (UserPlaylistDto dto : pageData.getPlaylist()) {
                if (dto == null || dto.getId() == null) {
                    continue;
                }
                UserPlaylist playlist = dto.toUserPlaylist();
                byId.putIfAbsent(playlist.id(), playlist);
            }
            // 上游的 limit 并不严格（实测 limit=100 返回 101 条），偏移量按实际返回条数推进，避免重复与漏取
            offset += pageData.getPlaylist().size();
            if (!Boolean.TRUE.equals(pageData.getMore())) {
                break;
            }
        }
        return new ArrayList<>(byId.values());
    }

    /** 拼接网易云接口地址：基址末尾的斜杠会被去掉，避免出现双斜杠。 */
    private String normalizeBase(String raw) {
        String base = StringUtils.defaultIfBlank(raw, "http://127.0.0.1:3000").trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base;
    }

    /**
     * 请求云音乐接口并返回响应体；超时 / 网络异常统一抛 {@link CloudMusicRequestException}。
     */
    private String requestBody(String url) {
        try (HttpResponse response = httpClient.get(url).execute()) {
            return response.body();
        } catch (IORuntimeException | HttpException e) {
            throw new CloudMusicRequestException(
                    "上游请求失败或超时（connect=" + httpClient.getConnectTimeoutMs()
                            + "ms, read=" + httpClient.getReadTimeoutMs() + "ms）：" + e.getMessage(), e);
        }
    }

    private UserPlaylistPage parsePage(String json) {
        if (StringUtils.isBlank(json)) {
            log.error("歌单列表接口返回空响应体");
            return null;
        }
        try {
            return objectMapper.readValue(json, UserPlaylistPage.class);
        } catch (IOException | RuntimeException e) {
            log.error("解析歌单列表失败: error={}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * 歌单摘要（只保留判断「是否更新过」与展示需要的字段）。
     *
     * @param id                  歌单 ID
     * @param name                歌单名
     * @param trackCount          曲目数
     * @param updateTime          歌单最后修改时间（毫秒）
     * @param trackUpdateTime     曲目最后变动时间（毫秒）
     * @param trackNumberUpdateTime 曲目数量最后变动时间（毫秒）
     */
    public record UserPlaylist(long id, String name, int trackCount, long updateTime,
                               long trackUpdateTime, long trackNumberUpdateTime) {

        /**
         * 歌单最后一次变动时间：三个时间戳取最大值。
         *
         * <p>只看 {@code updateTime} 会漏掉「只加曲不改歌单元信息」的情况 —— 那才是维护者最常见的操作。
         */
        public long lastChangedAt() {
            return Math.max(updateTime, Math.max(trackUpdateTime, trackNumberUpdateTime));
        }
    }

    /** 上游返回的一页歌单 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class UserPlaylistPage {

        private Boolean more;
        private List<UserPlaylistDto> playlist;

        public Boolean getMore() {
            return more;
        }

        public void setMore(Boolean more) {
            this.more = more;
        }

        public List<UserPlaylistDto> getPlaylist() {
            return playlist;
        }

        public void setPlaylist(List<UserPlaylistDto> playlist) {
            this.playlist = playlist;
        }
    }

    /** 上游返回的单条歌单 */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class UserPlaylistDto {

        private Long id;
        private String name;
        private Integer trackCount;
        private Long updateTime;
        private Long trackUpdateTime;
        private Long trackNumberUpdateTime;

        UserPlaylist toUserPlaylist() {
            return new UserPlaylist(
                    id == null ? 0L : id,
                    name == null ? "" : name,
                    trackCount == null ? 0 : trackCount,
                    updateTime == null ? 0L : updateTime,
                    trackUpdateTime == null ? 0L : trackUpdateTime,
                    trackNumberUpdateTime == null ? 0L : trackNumberUpdateTime);
        }

        public Long getId() {
            return id;
        }

        public void setId(Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(String name) {
            this.name = name;
        }

        public Integer getTrackCount() {
            return trackCount;
        }

        public void setTrackCount(Integer trackCount) {
            this.trackCount = trackCount;
        }

        public Long getUpdateTime() {
            return updateTime;
        }

        public void setUpdateTime(Long updateTime) {
            this.updateTime = updateTime;
        }

        public Long getTrackUpdateTime() {
            return trackUpdateTime;
        }

        public void setTrackUpdateTime(Long trackUpdateTime) {
            this.trackUpdateTime = trackUpdateTime;
        }

        public Long getTrackNumberUpdateTime() {
            return trackNumberUpdateTime;
        }

        public void setTrackNumberUpdateTime(Long trackNumberUpdateTime) {
            this.trackNumberUpdateTime = trackNumberUpdateTime;
        }
    }
}
