package info.tongrenlu.service;

import cn.hutool.core.io.IORuntimeException;
import cn.hutool.http.HttpException;
import cn.hutool.http.HttpResponse;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.plugins.pagination.PageDTO;
import com.fasterxml.jackson.databind.ObjectMapper;
import info.tongrenlu.domain.*;
import info.tongrenlu.mapper.ArticleMapper;
import info.tongrenlu.mapper.ArticleTagMapper;
import info.tongrenlu.mapper.TagMapper;
import info.tongrenlu.mapper.TrackMapper;
import info.tongrenlu.model.*;
import info.tongrenlu.push.AlbumPublishedEvent;
import info.tongrenlu.push.PublishEventCollector;
import info.tongrenlu.support.CloudMusicAlbumFetchException;
import info.tongrenlu.support.CloudMusicHttpClient;
import info.tongrenlu.support.CloudMusicRequestException;
import lombok.RequiredArgsConstructor;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.stream.Stream;

@Service
@Transactional
@RequiredArgsConstructor
@Slf4j
public class HomeMusicService {
    public static final String ARTIST = "artist";
    public static final String EVENT = "event";
    public static final String ORIGINAL_TRACK = "original_track";
    public static final String ORIGINAL_GAME = "original_game";
    public static final String M_ARTICLE = "m_article";
    public static final int SEARCH_TYPE_ALBUM = 10;
    public static final int SEARCH_TYPE_ARTIST = 100;

    private final ArticleMapper articleMapper;
    private final TrackMapper trackMapper;
    private final TagMapper tagMapper;
    private final ArticleTagMapper articleTagMapper;
    private final ArtistService artistService;

    /**
     * 云音乐接口 HTTP 客户端：统一设置连接/读取超时，避免上游卡住时无限期挂起。
     */
    private final CloudMusicHttpClient cloudMusicHttpClient = new CloudMusicHttpClient();

    /**
     * 专辑发布事件收集器：把「新发布的专辑」攒起来，由定时任务汇总成邮件 / 服务器酱通知。
     *
     * <p>用字段注入而不是构造参数：HomeMusicService 被多处手工 new（测试），改构造签名会连累一片；
     * 而且没启用推送时这个依赖可以不存在，调用处一律判空。
     */
    @Autowired(required = false)
    private PublishEventCollector publishEventCollector;

    /**
     * 网易云接口基址。默认指向本机自建的 NeteaseCloudMusicApi（0.0.0.0:3000），
     * 可用环境变量 CLOUD_MUSIC_API_BASE 覆盖；不再依赖第三方镜像站。
     */
    @Value("${app.cloud-music-api.base:http://127.0.0.1:3000}")
    private String cloudMusicApiBase;

    /** 拼接网易云接口地址：基址末尾的斜杠会被去掉，避免出现双斜杠。 */
    private String cloudMusicApi(String path) {
        String base = StringUtils.defaultIfBlank(cloudMusicApiBase, "http://127.0.0.1:3000").trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + path;
    }

    /**
     * 请求云音乐接口并返回响应体。
     *
     * <p>连接/读取超时由 {@link CloudMusicHttpClient} 统一控制（默认连接 10s、读取 60s）；
     * 超时或网络异常时抛出 {@link CloudMusicRequestException}（属于可重试的临时故障）。
     */
    private String requestCloudMusicBody(String url) {
        try (HttpResponse response = cloudMusicHttpClient.get(url).execute()) {
            return response.body();
        } catch (IORuntimeException | HttpException e) {
            throw new CloudMusicRequestException(
                    "上游请求失败或超时（connect=" + cloudMusicHttpClient.getConnectTimeoutMs()
                            + "ms, read=" + cloudMusicHttpClient.getReadTimeoutMs() + "ms）：" + e.getMessage(), e);
        }
    }

    /**
     * 请求云音乐接口并返回响应体；请求失败时降级为 null（旧行为，供既有调用点使用）。
     */
    private String fetchCloudMusicBody(String url) {
        try {
            return requestCloudMusicBody(url);
        } catch (CloudMusicRequestException e) {
            log.error("云音乐接口请求失败或超时: url={}, connectTimeout={}ms, readTimeout={}ms, error={}",
                    url, cloudMusicHttpClient.getConnectTimeoutMs(), cloudMusicHttpClient.getReadTimeoutMs(),
                    e.getMessage(), e);
            return null;
        }
    }

    public Page<ArticleBean> searchMusic(String keyword, int pageNumber, int pageSize, String orderBy, String tag) {
        LambdaQueryWrapper<ArticleBean> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.isNotNull(ArticleBean::getCloudMusicId);
        queryWrapper.eq(ArticleBean::getPublishFlg, "1")
                .and(StringUtils.isNotBlank(keyword), wrapper -> wrapper.like(ArticleBean::getTitle, keyword)
                        .or().like(ArticleBean::getDescription, keyword));

        // 根据标签筛选
        if (StringUtils.isNotBlank(tag)) {
            // 通过标签ID筛选专辑
            LambdaQueryWrapper<ArticleTagBean> tagQueryWrapper = new LambdaQueryWrapper<>();
            LambdaQueryWrapper<TagBean> tagNameQuery = new LambdaQueryWrapper<>();
            tagNameQuery.eq(TagBean::getTag, tag);
            TagBean tagBean = tagMapper.selectOne(tagNameQuery);
            if (tagBean != null) {
                tagQueryWrapper.eq(ArticleTagBean::getTagId, tagBean.getId());
                tagQueryWrapper.eq(ArticleTagBean::getType, M_ARTICLE);
                List<ArticleTagBean> articleTags = articleTagMapper.selectList(tagQueryWrapper);
                List<Long> articleIds = articleTags.stream()
                        .map(ArticleTagBean::getArticleId)
                        .toList();
                if (!articleIds.isEmpty()) {
                    queryWrapper.in(ArticleBean::getId, articleIds);
                } else {
                    // 如果没有匹配的专辑，返回空结果
                    queryWrapper.eq(ArticleBean::getId, -1L);
                }
            } else {
                // 标签不存在，返回空结果
                queryWrapper.eq(ArticleBean::getId, -1L);
            }
        }

        // 根据排序字段设置排序规则
        switch (orderBy) {
            case "accessCount" -> queryWrapper.orderByDesc(ArticleBean::getAccessCount);
            case "title" -> queryWrapper.orderByAsc(ArticleBean::getTitle);
            case "publishDate" -> queryWrapper.orderByDesc(ArticleBean::getPublishDate);
            default -> queryWrapper.orderByDesc(ArticleBean::getId);
        }

        return this.articleMapper.selectPage(new PageDTO<>(pageNumber, pageSize), queryWrapper);
    }

    public AlbumDetailBean getAlbumDetail(Long albumId) {
        // 获取专辑基本信息
        ArticleBean article = this.articleMapper.selectById(albumId);
        if (article == null) {
            return null;
        }

        // 获取专辑的曲目列表
        LambdaQueryWrapper<TrackBean> trackQueryWrapper = new LambdaQueryWrapper<>();
        trackQueryWrapper.eq(TrackBean::getArticleId, albumId);
        trackQueryWrapper.orderByAsc(TrackBean::getTrackNumber);

        List<TrackBean> tracks = this.trackMapper.selectList(trackQueryWrapper);

        // 获取点赞数和评论数
        int likeCount = getLikeCount(albumId);
        int commentCount = getCommentCount(albumId);

        // 获取艺术家名称：优先从 article 获取，否则从标签关联表获取
        String artist = article.getArtist();
        if (artist == null || artist.isBlank()) {
            artist = this.articleTagMapper.findArtistNameByArticleId(albumId);
        }

        // 构建专辑详情对象
        AlbumDetailBean albumDetail = new AlbumDetailBean();
        albumDetail.setId(article.getId());
        albumDetail.setTitle(article.getTitle());
        albumDetail.setDescription(article.getDescription());
        albumDetail.setPublishDate(article.getPublishDate());
        albumDetail.setAccessCount(article.getAccessCount());
        albumDetail.setLikeCount(likeCount);
        albumDetail.setCommentCount(commentCount);
        albumDetail.setCloudMusicId(article.getCloudMusicId());
        albumDetail.setCloudMusicPicUrl(article.getCloudMusicPicUrl());
        albumDetail.setTracks(tracks);
        albumDetail.setArtist(artist);
        return albumDetail;
    }

    // 获取点赞数的辅助方法
    private int getLikeCount(Long albumId) {
        // 这里需要根据实际的数据访问逻辑来实现
        // 暂时返回0，实际项目中需要通过Mapper查询r_like表
        return 0;
    }

    // 获取评论数的辅助方法
    private int getCommentCount(Long albumId) {
        // 这里需要根据实际的数据访问逻辑来实现
        // 可以通过查询m_comment表来获取
        // 暂时返回0，实际项目中需要实现
        return 0;
    }

    public TrackBean getTrackById(Long id) {
        return trackMapper.selectById(id);
    }

    public Map<String, Long> getAlbumStats() {
        // 获取已发布专辑数量 (publishFlg = "1")
        LambdaQueryWrapper<ArticleBean> publishedQuery = new LambdaQueryWrapper<>();
        publishedQuery.eq(ArticleBean::getPublishFlg, "1");
        long publishedCount = articleMapper.selectCount(publishedQuery);

        // 获取所有专辑总数
        LambdaQueryWrapper<ArticleBean> totalQuery = new LambdaQueryWrapper<>();
        long totalCount = articleMapper.selectCount(totalQuery);

        Map<String, Long> stats = new HashMap<>();
        stats.put("total", totalCount);
        stats.put("published", publishedCount);
        return stats;
    }

    /**
     * Report an error for an album by setting its publishFlg to "0"
     *
     * @param albumId the ID of the album to mark as having an error
     * @return true if successful, false otherwise
     */
    @Transactional
    public boolean reportAlbumError(Long albumId) {
        try {
            // Find the ArticleBean (album) by ID
            ArticleBean article = this.articleMapper.selectById(albumId);

            if (article == null) {
                // Album not found
                return false;
            }

            // Set its publishFlg to "0" to mark it as having an error
            article.setPublishFlg("0");
            article.setCloudMusicId(null);
            article.setCloudMusicPicUrl(null);

            // Update the record in the database using the articleMapper
            int updateResult = this.articleMapper.updateById(article);

            // Return true if successful (updateResult should be 1), false otherwise
            return updateResult > 0;

        } catch (Exception e) {
            // Log the error if needed
            // logger.error("Error reporting album error for albumId: {}", albumId, e);
            return false;
        }
    }

    /**
     * 获取未发布专辑列表（publishFlg=0 或 2）
     * 按id正向排序，分页显示
     *
     * @param pageNumber 页码
     * @param pageSize   每页数量
     * @return 分页的未发布专辑列表
     */
    public Page<ArticleBean> getUnpublishedAlbums(int pageNumber, int pageSize) {
        LambdaQueryWrapper<ArticleBean> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.in(ArticleBean::getPublishFlg, "0")
                .orderByAsc(ArticleBean::getId);
        return this.articleMapper.selectPage(new PageDTO<>(pageNumber, pageSize), queryWrapper);
    }

    /**
     * 更新专辑信息并发布
     * 更新专辑的云音乐ID、标题、图片URL，并将publishFlg设置为1
     *
     * @param albumId          专辑ID
     * @param cloudMusicId     云音乐ID
     * @param title            专辑标题
     * @param cloudMusicPicUrl 云音乐图片URL
     * @return 操作是否成功
     */
    @Transactional
    public boolean updateAlbum(Long albumId, Long cloudMusicId, String title, String cloudMusicPicUrl) {
        try {
            ArticleBean articleBean = this.articleMapper.selectById(albumId);

            if (articleBean == null) {
                log.error("Album not found: {}", albumId);
                return false;
            }

            CloudMusicAlbum cloudMusicAlbum = getCloudMusicAlbumById(cloudMusicId);
            if (cloudMusicAlbum != null) {
                articleBean.setCloudMusicName(cloudMusicAlbum.getName());
                articleBean.setDescription(cloudMusicAlbum.getDescription());
                articleMapper.insertOrUpdate(articleBean);
                log.info("# 云音乐专辑名称: {}", cloudMusicAlbum.getName());

                cloudMusicAlbum.getArtists().forEach(artist -> {
                    TagBean artistTag = getTagByType(artist.getName(), ARTIST, null);
                    saveArticleTag(articleBean, artistTag.getId());
                });

                List<CloudMusicTrack> songs = cloudMusicAlbum.getSongs();
                saveCloudMusicTrackList(songs, articleBean);
            }

            // 发布前记住旧状态：只有「此前没发布过」才值得通知订阅者，重复发布不重复通知
            boolean newlyPublished = !"1".equals(articleBean.getPublishFlg());

            articleBean.setCloudMusicId(cloudMusicId);
            articleBean.setCloudMusicPicUrl(cloudMusicPicUrl);
            articleBean.setCloudMusicName(title);
            articleBean.setPublishFlg("1");

            int updateResult = this.articleMapper.updateById(articleBean);
            if (updateResult > 0 && newlyPublished) {
                collectPublished(articleBean);
            }

            return updateResult > 0;

        } catch (Exception e) {
            log.error("Error updating album {}", albumId, e);
            throw e;
        }
    }

    @SneakyThrows
    public void saveCloudMusicTrackList(List<CloudMusicTrack> songs, ArticleBean musicBean) {
        LambdaQueryWrapper<TrackBean> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(TrackBean::getArticleId, musicBean.getId());
        trackMapper.delete(queryWrapper);

        songs.forEach(track -> {
            log.info("* 曲目名称: {}.{}, 网易云ID：{}", track.getNo(), track.getName(), track.getId());
            TrackBean trackBean = new TrackBean();
            trackBean.setArticleId(musicBean.getId());
            trackBean.setName(track.getName());
            trackBean.setCloudMusicId(track.getId());
            trackBean.setDisc(track.getCd());
            trackBean.setTrackNumber(track.getNo());
            trackBean.setOriginal(String.join(", ", track.getAlia()));
            trackMapper.insertOrUpdate(trackBean);
        });
    }

    public TagBean getTagByType(String tag, String type, String description) {
        LambdaQueryWrapper<TagBean> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(TagBean::getTag, tag);
        queryWrapper.eq(TagBean::getType, type);
        TagBean artistTag = Optional.ofNullable(tagMapper.selectOne(queryWrapper))
                .orElseGet(() -> {
                    TagBean tagBean = new TagBean();
                    tagBean.setTag(tag);
                    tagBean.setType(type);
                    return tagBean;
                });
        if (StringUtils.isNotBlank(description)) {
            artistTag.setText(description);
        }
        tagMapper.insertOrUpdate(artistTag);
        return artistTag;
    }

    /**
     * 获取专辑详情（旧签名）：失败统一降级为 null，保持既有调用点的行为不变。
     */
    public CloudMusicAlbum getCloudMusicAlbumById(Long id) {
        try {
            return getCloudMusicAlbumByIdOrThrow(id);
        } catch (CloudMusicAlbumFetchException e) {
            log.error("get album {} error: {}", id, e.getMessage(), e);
            return null;
        }
    }

    /**
     * 获取专辑详情，失败时按原因抛出可区分的异常：
     * <ul>
     *   <li>上游超时 / IO 异常 → retryable = true（临时故障）</li>
     *   <li>响应解析失败 / 空响应 → retryable = true</li>
     *   <li>上游返回 code != 200 → retryable = false（永久失败，重试无用）</li>
     * </ul>
     */
    CloudMusicAlbum getCloudMusicAlbumByIdOrThrow(Long id) {
        String url = UriComponentsBuilder.fromUriString(cloudMusicApi("/album"))
                .queryParam("id", id)
                .build()
                .toString();

        String json;
        try {
            json = requestCloudMusicBody(url);
        } catch (CloudMusicRequestException e) {
            throw new CloudMusicAlbumFetchException(id, e.getMessage(), true, e);
        }

        CloudMusicAlbumDetailResponse musicDetailResponse;
        try {
            musicDetailResponse = new ObjectMapper().readValue(json, CloudMusicAlbumDetailResponse.class);
        } catch (IOException e) {
            throw new CloudMusicAlbumFetchException(id, "响应解析失败: " + e.getMessage(), true, e);
        }
        if (musicDetailResponse == null) {
            throw new CloudMusicAlbumFetchException(id, "上游返回空响应", true);
        }
        if (musicDetailResponse.getCode() != 200) {
            throw new CloudMusicAlbumFetchException(id, "上游返回 code=" + musicDetailResponse.getCode(), false);
        }

        CloudMusicAlbum album = musicDetailResponse.getAlbum();
        if (album == null) {
            throw new CloudMusicAlbumFetchException(id, "上游未返回专辑信息", true);
        }
        album.setSongs(musicDetailResponse.getSongs());
        return album;
    }


    public void saveArticleTag(ArticleBean musicBean, Long tagId) {
        LambdaQueryWrapper<ArticleTagBean> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(ArticleTagBean::getArticleId, musicBean.getId());
        queryWrapper.eq(ArticleTagBean::getTagId, tagId);
        ArticleTagBean articleTagBean = Optional.ofNullable(articleTagMapper.selectOne(queryWrapper))
                .orElseGet(() -> {
                    ArticleTagBean bean = new ArticleTagBean();
                    bean.setArticleId(musicBean.getId());
                    bean.setTagId(tagId);
                    return bean;
                });

        articleTagBean.setType(M_ARTICLE);
        articleTagMapper.insertOrUpdate(articleTagBean);
    }

    /**
     * 标记专辑为无匹配状态
     * 将publishFlg设置为2，表示该专辑在网易云音乐中没有对应的结果
     *
     * @param albumId 专辑ID
     * @return 操作是否成功
     */
    @Transactional(rollbackFor = Exception.class)
    public boolean markAsNoMatch(Long albumId) {
        try {
            ArticleBean article = this.articleMapper.selectById(albumId);

            if (article == null) {
                log.error("Album not found: {}", albumId);
                return false;
            }

            article.setPublishFlg("2");

            int updateResult = this.articleMapper.updateById(article);

            return updateResult > 0;

        } catch (Exception e) {
            log.error("Error marking album {} as no match", albumId, e);
            throw e;
        }
    }

    public void insertOrUpdate(ArticleBean articleBean) {
        articleMapper.insertOrUpdate(articleBean);
    }

    public void saveTrackBeanList(List<TrackBean> trackBeanList) {
        trackBeanList.stream()
                .map(trackBean -> {
                    LambdaQueryWrapper<TrackBean> queryWrapper = new LambdaQueryWrapper<>();
                    queryWrapper.eq(TrackBean::getArticleId, trackBean.getArticleId());
                    queryWrapper.eq(StringUtils.isNotBlank(trackBean.getDisc()), TrackBean::getDisc, trackBean.getDisc());
                    queryWrapper.eq(TrackBean::getTrackNumber, trackBean.getTrackNumber());
                    List<TrackBean> trackBeans = trackMapper.selectList(queryWrapper);
                    if (trackBeans.size() != 1) {
                        trackMapper.delete(queryWrapper);
                    }
                    return trackBeans.stream().findFirst().orElse(trackBean);
                })
                .forEach(trackMapper::insertOrUpdate);
    }

    public ArticleBean getByTitle(String title) {
        LambdaQueryWrapper<ArticleBean> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(ArticleBean::getTitle, title);
        return articleMapper.selectOne(queryWrapper);
    }

    public ArticleBean getByArtistAndCode(String artistName, String code) {
        LambdaQueryWrapper<ArticleBean> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(ArticleBean::getArtist, artistName);
        queryWrapper.eq(ArticleBean::getCode, code);
        return articleMapper.selectOne(queryWrapper);
    }

    public CloudMusicSearchAlbumResponse searchCloudMusicAlbum(String[] keywords, int limit, int offset) {
        String url = UriComponentsBuilder.fromUriString(cloudMusicApi("/cloudsearch"))
                .queryParam("keywords", Arrays.stream(keywords).map(keyword -> URLEncoder.encode(keyword, StandardCharsets.UTF_8)).toArray())
                .queryParam("limit", limit)
                .queryParam("offset", offset)
                .queryParam("type", SEARCH_TYPE_ALBUM)
                .build()
                .toString();
        log.info("Searching cloud music: {}", url);

        String json = fetchCloudMusicBody(url);
        if (json == null) {
            return null;
        }
        try {
            return new ObjectMapper().readValue(json, CloudMusicSearchAlbumResponse.class);
        } catch (IOException e) {
            log.error("解析云音乐专辑搜索结果失败: url={}, error={}", url, e.getMessage(), e);
        }
        return null;
    }

    public CloudMusicSearchArtistResponse searchCloudMusicArtist(String[] keywords, int limit, int offset) {
        String url = UriComponentsBuilder.fromUriString(cloudMusicApi("/cloudsearch"))
                .queryParam("keywords", Arrays.stream(keywords).map(keyword -> URLEncoder.encode(keyword, StandardCharsets.UTF_8)).toArray())
                .queryParam("limit", limit)
                .queryParam("offset", offset)
                .queryParam("type", SEARCH_TYPE_ARTIST)
                .build()
                .toString();
        log.info("Searching cloud music: {}", url);

        String json = fetchCloudMusicBody(url);
        if (json == null) {
            return null;
        }
        try {
            return new ObjectMapper().readValue(json, CloudMusicSearchArtistResponse.class);
        } catch (IOException e) {
            log.error("解析云音乐歌手搜索结果失败: url={}, error={}", url, e.getMessage(), e);
        }
        return null;
    }

    @Transactional(rollbackFor = Exception.class)
    public void saveCloudMusicAlbum(Long cloudMusicId) {
        // 取不到专辑时显式抛出 CloudMusicAlbumFetchException（不再静默 return）：
        // 静默 return 会让调用方把「未入库」当成「导入成功」并推进进度序号，专辑被永久静默跳过。
        CloudMusicAlbum cloudMusicAlbum = this.getCloudMusicAlbumByIdOrThrow(cloudMusicId);

        // 这张专辑此前发布过吗：每日导入会反复重导同一批专辑，
        // 只有「真正首次发布」（库里没有，或之前没发布过）才通知订阅者，否则天天重复打扰
        boolean newlyPublished = isNotPublishedYet(cloudMusicAlbum.getId());

        ArticleBean articleBean = new ArticleBean();
        articleBean.setTitle(cloudMusicAlbum.getName());
        articleBean.setAccessCount(0);
        articleBean.setCloudMusicName(cloudMusicAlbum.getName());
        articleBean.setCloudMusicId(cloudMusicAlbum.getId());
        articleBean.setCloudMusicPicUrl(cloudMusicAlbum.getPicUrl());
        articleBean.setDescription(cloudMusicAlbum.getDescription());
        articleBean.setPublishFlg("1");
        articleBean.setPublishDate(new Date(cloudMusicAlbum.getPublishTime()));

        this.insertOrUpdate(articleBean);

        cloudMusicAlbum.getArtists().forEach(artist -> {
            this.saveArtist(artist);
            TagBean artistTag = this.getTagByType(artist.getName(), HomeMusicService.ARTIST, null);
            this.saveArticleTag(articleBean, artistTag.getId());
        });

        List<CloudMusicTrack> songs = cloudMusicAlbum.getSongs();
        this.saveCloudMusicTrackList(songs, articleBean);

        if (newlyPublished) {
            collectPublished(articleBean);
        }
        log.info("save cloud music album: {}", cloudMusicAlbum.getName());
    }

    /**
     * 该网易云专辑在站内是否「此前没有发布过」。
     */
    private boolean isNotPublishedYet(Long cloudMusicId) {
        LambdaQueryWrapper<ArticleBean> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(ArticleBean::getCloudMusicId, cloudMusicId);
        List<ArticleBean> existing = articleMapper.selectList(queryWrapper);
        if (existing.isEmpty()) {
            return true;
        }
        return existing.stream().noneMatch(article -> "1".equals(article.getPublishFlg()));
    }

    /**
     * 记录一个「专辑发布」事件（供订阅通知汇总）。
     *
     * <p>通知失败绝不能影响发布本身，所以这里只收集不发送，异常也只记日志。
     */
    private void collectPublished(ArticleBean articleBean) {
        if (publishEventCollector == null) {
            return;
        }
        try {
            publishEventCollector.collect(new AlbumPublishedEvent(
                    articleBean.getId(),
                    articleBean.getTitle(),
                    articleBean.getArtist(),
                    articleBean.getCloudMusicPicUrl(),
                    articleBean.getCloudMusicId(),
                    articleBean.getPublishDate() != null ? articleBean.getPublishDate() : new Date()));
        } catch (RuntimeException e) {
            log.error("记录专辑发布事件失败: albumId={}, error={}", articleBean.getId(), e.getMessage(), e);
        }
    }

    public void saveArtist(CloudMusicArtist artist) {
        ArtistBean artistBean = new ArtistBean();
        artistBean.setName(artist.getName());

        long cloudMusicArtistId = artist.getId();
        artistBean.setCloudMusicId(cloudMusicArtistId);
        artistBean.setCloudMusicName(artist.getName());
        artistBean.setCloudMusicPicUrl(artist.getPicUrl());

        LambdaQueryWrapper<ArtistBean> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(ArtistBean::getCloudMusicId, artistBean.getCloudMusicId());
        ArtistBean bean = Optional.ofNullable(artistService.getBaseMapper().selectOne(queryWrapper)).orElse(artistBean);
        if (bean.getDescription() == null) {
            String description = getDescription(cloudMusicArtistId);
            bean.setDescription(description);
            TagBean tagBean = getTagByType(artist.getName(), HomeMusicService.ARTIST, description);
            artistBean.setTagId(tagBean.getId());
        }
        artistService.saveOrUpdate(bean);
    }

    public String getDescription(long id) {
        String url = UriComponentsBuilder.fromUriString(cloudMusicApi("/artist/desc"))
                .queryParam("id", id)
                .build()
                .toString();
        log.info("Artist desc: {}", url);

        String json = fetchCloudMusicBody(url);
        if (json == null) {
            return null;
        }
        try {
            CloudMusicArtistDescResponse artistDetailResponse = new ObjectMapper().readValue(json, CloudMusicArtistDescResponse.class);
            if (artistDetailResponse == null) {
                return null;
            }
            int code = artistDetailResponse.getCode();
            if (code != 200) {
                return null;
            }


            CloudMusicText brief = new CloudMusicText();
            brief.setTi("简介");
            brief.setText(artistDetailResponse.getBriefDesc());

            StringBuilder markDownBuilder = new StringBuilder();
            Stream.concat(Stream.of(brief), artistDetailResponse.getIntroduction().stream())
                    .filter(desc -> StringUtils.isNotBlank(desc.getTi()))
                    .filter(desc -> StringUtils.isNotBlank(desc.getText()))
                    .forEach(desc -> {
                        markDownBuilder.append("# ").append(desc.getTi()).append("\n");
                        markDownBuilder.append(" ").append(desc.getText()).append("\n\n");
                    });
            return markDownBuilder.toString();
        } catch (IOException e) {
            log.error("解析云音乐歌手简介失败: url={}, error={}", url, e.getMessage(), e);
        }
        return null;
    }

    public CloudMusicArtistDetail getArtistDetail(long id) {
        String url = UriComponentsBuilder.fromUriString(cloudMusicApi("/artist/detail"))
                .queryParam("id", id)
                .build()
                .toString();
        log.info("Artist detail: {}", url);

        String json = fetchCloudMusicBody(url);
        if (json == null) {
            return null;
        }
        try {
            CloudMusicArtistDetailResponse artistDetailResponse = new ObjectMapper().readValue(json, CloudMusicArtistDetailResponse.class);
            if (artistDetailResponse == null) {
                return null;
            }
            int code = artistDetailResponse.getCode();
            if (code != 200) {
                return null;
            }

            CloudMusicArtistDetailData data = artistDetailResponse.getData();
            if (data == null) {
                return null;
            }
            return data.getArtist();
        } catch (IOException e) {
            log.error("解析云音乐歌手详情失败: url={}, error={}", url, e.getMessage(), e);
        }
        return null;
    }

    /**
     * 随机获取一个已发布的专辑
     *
     * @return 随机专辑详情，如果没有已发布专辑则返回null
     */
    public AlbumDetailBean getRandomAlbum() {
        // 查询已发布的专辑总数
        LambdaQueryWrapper<ArticleBean> countQuery = new LambdaQueryWrapper<>();
        countQuery.eq(ArticleBean::getPublishFlg, "1");
        long publishedCount = articleMapper.selectCount(countQuery);

        if (publishedCount == 0) {
            return null;
        }

        // 随机选择一个偏移量
        int randomOffset = new Random().nextInt((int) publishedCount);

        // 查询该随机位置的一个专辑
        LambdaQueryWrapper<ArticleBean> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(ArticleBean::getPublishFlg, "1");
        queryWrapper.orderByAsc(ArticleBean::getId);
        queryWrapper.last("LIMIT " + randomOffset + ", 1");

        ArticleBean randomArticle = articleMapper.selectOne(queryWrapper);

        if (randomArticle == null) {
            return null;
        }

        return getAlbumDetail(randomArticle.getId());
    }

    /**
     * 随机获取多个已发布专辑的封面信息
     * 用于首页 hero 区域展示，只返回必要字段（id, title, cloudMusicPicUrl）
     *
     * @param count 需要获取的专辑数量
     * @return 随机专辑列表
     */
    public List<ArticleBean> getRandomAlbums(int count) {
        // 查询已发布的专辑总数
        LambdaQueryWrapper<ArticleBean> countQuery = new LambdaQueryWrapper<>();
        countQuery.eq(ArticleBean::getPublishFlg, "1");
        countQuery.isNotNull(ArticleBean::getCloudMusicPicUrl);
        long publishedCount = articleMapper.selectCount(countQuery);

        if (publishedCount == 0) {
            return Collections.emptyList();
        }

        // 限制最大数量
        int actualCount = (int) Math.min(count, publishedCount);

        // 使用 ORDER BY RAND() 获取随机专辑
        // 对于大数据量可考虑优化为应用层随机
        LambdaQueryWrapper<ArticleBean> queryWrapper = new LambdaQueryWrapper<>();
        queryWrapper.eq(ArticleBean::getPublishFlg, "1");
        queryWrapper.isNotNull(ArticleBean::getCloudMusicPicUrl);
        queryWrapper.last("ORDER BY RAND() LIMIT " + actualCount);

        return articleMapper.selectList(queryWrapper);
    }

    // ==================== 歌单专辑导入相关方法 ====================

    /**
     * 获取歌单曲目列表（单页）
     *
     * @param playlistId 歌单ID
     * @param limit      每页数量
     * @param offset     偏移量
     * @return 歌单曲目响应
     */
    public CloudMusicPlaylistResponse getCloudMusicPlaylistTracks(Long playlistId, int limit, int offset) {
        String url = UriComponentsBuilder.fromUriString(cloudMusicApi("/playlist/track/all"))
                .queryParam("id", playlistId)
                .queryParam("limit", limit)
                .queryParam("offset", offset)
                .build()
                .toString();
        log.info("Fetching playlist tracks: {}", url);

        String json = fetchCloudMusicBody(url);
        if (json == null) {
            return null;
        }
        try {
            CloudMusicPlaylistResponse playlistResponse = new ObjectMapper().readValue(json, CloudMusicPlaylistResponse.class);
            if (playlistResponse == null) {
                return null;
            }
            int code = playlistResponse.getCode();
            if (code != 200) {
                log.warn("Playlist API returned code: {}", code);
                return null;
            }
            return playlistResponse;
        } catch (IOException e) {
            log.error("解析云音乐歌单曲目失败: url={}, error={}", url, e.getMessage(), e);
        }
        return null;
    }

    /**
     * 获取歌单中所有专辑ID（去重）
     * 分页获取所有歌曲，提取专辑ID并去重
     *
     * @param playlistId 歌单ID
     * @return 去重后的专辑ID列表
     */
    public List<Long> getAllPlaylistAlbumIds(Long playlistId) {
        Set<Long> albumIds = new LinkedHashSet<>();
        int offset = 0;
        int pageSize = 500;

        while (true) {
            CloudMusicPlaylistResponse response = getCloudMusicPlaylistTracks(playlistId, pageSize, offset);
            if (response == null || response.getSongs() == null || response.getSongs().isEmpty()) {
                break;
            }

            for (CloudMusicPlaylistTrack track : response.getSongs()) {
                if (track.getAl() != null && track.getAl().getId() > 0) {
                    albumIds.add(track.getAl().getId());
                }
            }

            log.info("Fetched playlist tracks: offset={}, count={}, albums so far={}",
                    offset, response.getSongs().size(), albumIds.size());

            if (response.getSongs().size() < pageSize) {
                break;
            }
            offset += pageSize;

            // 添加请求间隔，避免触发限流
            try {
                Thread.sleep(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }

        log.info("Total unique albums in playlist {}: {}", playlistId, albumIds.size());
        return albumIds.stream().distinct().toList();
    }

    /**
     * 获取热门标签列表
     * 返回被最多专辑使用的标签（按使用次数降序）
     *
     * @param limit 返回数量限制
     * @return 热门标签列表
     */
    public List<Map<String, Object>> getPopularTags(int limit) {
        return articleTagMapper.getPopularTags(limit);
    }

    /**
     * 搜索单曲
     * 根据关键字搜索曲目，支持按曲目名称、原曲名、云音乐名搜索
     *
     * @param keyword  搜索关键字
     * @param limit    每页数量
     * @param offset   偏移量
     * @return 搜索结果列表
     */
    public List<Map<String, Object>> searchTracks(String keyword, int limit, int offset) {
        return trackMapper.searchTracks(keyword, limit, offset);
    }

    /**
     * 统计搜索单曲的总数
     *
     * @param keyword 搜索关键字
     * @return 匹配的曲目总数
     */
    public long countSearchTracks(String keyword) {
        return trackMapper.countSearchTracks(keyword);
    }
}