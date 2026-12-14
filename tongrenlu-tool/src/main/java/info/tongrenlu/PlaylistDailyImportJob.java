package info.tongrenlu;

import info.tongrenlu.support.CloudMusicRequestException;
import info.tongrenlu.support.CloudMusicUserPlaylistClient;
import info.tongrenlu.support.PlaylistDailyImportStateStore;
import info.tongrenlu.support.PlaylistProgressStore;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 每日歌单导入：每天 20:00 检查「最近 24 小时内更新过的歌单」，对命中的歌单执行专辑导入。
 *
 * <p><b>进程内调用，不走 HTTP</b>：直接复用 {@link PlaylistImportJob} 的导入引擎
 * （断点续传、失败分类、互斥锁、SSE 事件语义全部沿用既有实现），因此
 * <b>不涉及 HTTP Basic 认证</b>，也不受鉴权开关影响。
 *
 * <p><b>判定口径</b>：
 * <ul>
 *   <li>时间窗：默认最近 24 小时。上一轮没跑成时窗口自动扩成「距上次检查到现在」，补回漏掉的时段；</li>
 *   <li>更新时间：取 {@code updateTime} / {@code trackUpdateTime} / {@code trackNumberUpdateTime} 的最大值
 *       —— 维护者加曲时只刷新 {@code trackUpdateTime}，只看 {@code updateTime} 会永远漏掉；</li>
 *   <li>排除名单：{@code app.playlist-daily-import.exclude-ids} 里的歌单永不导入，也不在待办清单里；</li>
 *   <li>未完成歌单：命中但没导完的（超时、被占用、失败清单非空）进待办清单，下一轮无条件重试。</li>
 * </ul>
 *
 * <p><b>并发</b>：调度方法只负责「抢占 + 丢到后台线程」，导入本身可能跑几十分钟到几小时，
 * 不能占住 Spring 的调度线程（默认单线程，会把其它定时任务一起堵住）。
 * 同一时刻只允许一轮在跑（{@link AtomicBoolean} 抢占），上一轮没结束就跳过本轮。
 */
@Component
@Slf4j
public class PlaylistDailyImportJob implements AutoCloseable {

    private final PlaylistImportJob importJob;
    private final CloudMusicUserPlaylistClient playlistClient;
    private final PlaylistDailyImportStateStore stateStore;
    private final PlaylistProgressStore progressStore;
    private final long uid;
    private final int windowHours;
    private final int insertRetryBudget;
    private final Set<Long> excludedIds;
    private final Duration maxRunDuration;
    private final boolean enabled;
    private final ExecutorService worker;
    private final AtomicBoolean running = new AtomicBoolean(false);

    public PlaylistDailyImportJob(PlaylistImportJob importJob,
                                 CloudMusicUserPlaylistClient playlistClient,
                                 PlaylistDailyImportStateStore stateStore,
                                 PlaylistProgressStore progressStore,
                                 @Value("${app.playlist-daily-import.uid:1680858399}") long uid,
                                 @Value("${app.playlist-daily-import.window-hours:24}") int windowHours,
                                 @Value("${app.playlist-import.retry-budget:3}") int insertRetryBudget,
                                 @Value("${app.playlist-daily-import.exclude-ids:}") String excludeIds,
                                 @Value("${app.playlist-daily-import.max-duration-minutes:240}") int maxDurationMinutes,
                                 @Value("${app.playlist-daily-import.enabled:true}") boolean enabled) {
        this.importJob = importJob;
        this.playlistClient = playlistClient;
        this.stateStore = stateStore;
        this.progressStore = progressStore;
        this.uid = uid;
        this.windowHours = Math.max(1, windowHours);
        this.insertRetryBudget = Math.max(1, insertRetryBudget);
        this.excludedIds = parseIds(excludeIds);
        this.maxRunDuration = Duration.ofMinutes(Math.max(1, maxDurationMinutes));
        this.enabled = enabled;
        this.worker = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "playlist-daily-import");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 定时入口：每天 20:00（时区见 {@code app.playlist-daily-import.zone}，默认 Asia/Shanghai）。
     *
     * <p>这里只做「抢占 + 提交后台线程」，真正的导入在后台线程里跑，
     * 不会占住调度线程。
     */
    @Scheduled(cron = "${app.playlist-daily-import.cron:0 0 20 * * ?}",
            zone = "${app.playlist-daily-import.zone:Asia/Shanghai}")
    public void scheduledRun() {
        triggerAsync("定时触发");
    }

    /**
     * 触发一轮导入（异步）。上一轮还在跑时直接跳过，不会并发跑两轮。
     *
     * @param reason 触发来源，仅用于日志
     * @return true 表示本轮已提交后台执行
     */
    public boolean triggerAsync(String reason) {
        if (!enabled) {
            log.info("每日歌单导入未启用（app.playlist-daily-import.enabled=false），本次（{}）不执行", reason);
            return false;
        }
        if (!running.compareAndSet(false, true)) {
            log.warn("上一轮每日歌单导入还在进行中，本次（{}）跳过", reason);
            return false;
        }
        worker.submit(() -> {
            try {
                runOnce();
            } catch (RuntimeException e) {
                log.error("每日歌单导入执行异常: {}", e.getMessage(), e);
            } finally {
                running.set(false);
            }
        });
        return true;
    }

    /**
     * 执行一轮：拉歌单 → 选命中 → 逐个导入 → 落状态。
     */
    public DailyRunResult runOnce() {
        Instant now = Instant.now();
        PlaylistDailyImportStateStore.State state = stateStore.read();

        List<CloudMusicUserPlaylistClient.UserPlaylist> playlists;
        try {
            playlists = playlistClient.fetchAllPlaylists(uid);
        } catch (CloudMusicRequestException e) {
            log.error("拉取歌单列表失败，本轮不推进检查时间（下一轮仍会覆盖同一时间窗）: {}", e.getMessage(), e);
            return new DailyRunResult(0, 0, 0, 0, state.pending().size(), 0L, List.of(), List.copyOf(state.pending()));
        }
        if (playlists.isEmpty()) {
            log.error("拉取到的歌单列表为空，本轮不推进检查时间（避免把一整天的更新漏掉）");
            return new DailyRunResult(0, 0, 0, 0, state.pending().size(), 0L, List.of(), List.copyOf(state.pending()));
        }

        long cutoff = computeCutoff(now, state.lastCheckAt(), windowHours);
        Set<Long> validPending = validPending(playlists, state.pending());
        List<CloudMusicUserPlaylistClient.UserPlaylist> candidates =
                selectCandidates(playlists, cutoff, excludedIds, validPending);

        // 检查一旦成功就推进检查时间；导入没导完的由待办清单兜底，不会漏掉。
        // 循环前先把<b>全部候选</b>写进待办：整轮可能跑几小时，中途进程被杀 / 重启时，
        // 还没开始导入的歌单仍然留在待办里，下一轮会补上 —— 否则它们会被时间窗永久漏掉。
        Set<Long> pending = new LinkedHashSet<>(validPending);
        for (CloudMusicUserPlaylistClient.UserPlaylist playlist : candidates) {
            pending.add(playlist.id());
        }
        stateStore.save(new PlaylistDailyImportStateStore.State(now.toString(), List.copyOf(pending)));

        log.info("每日歌单导入开始：歌单总数 {}，时间窗起点 {}（窗口 {} 小时），命中 {} 个，排除名单 {} 个，待办 {} 个",
                playlists.size(), Instant.ofEpochMilli(cutoff), windowHours, candidates.size(), excludedIds, validPending.size());

        int imported = 0;
        int failed = 0;
        Instant deadline = now.plus(maxRunDuration);

        for (CloudMusicUserPlaylistClient.UserPlaylist playlist : candidates) {
            Duration remaining = Duration.between(Instant.now(), deadline);
            if (remaining.isNegative() || remaining.isZero()) {
                log.warn("本轮已用满时间预算（{} 分钟），歌单 {} 留到下一轮", maxRunDuration.toMinutes(), playlist.id());
                pending.add(playlist.id());
                continue;
            }
            ImportOutcome outcome = importPlaylist(playlist, remaining);
            if (outcome.success()) {
                imported++;
                pending.remove(playlist.id());
            } else {
                failed++;
                pending.add(playlist.id());
                log.warn("歌单 {} 本轮未完成（{}），已加入待办清单，下一轮重试", playlist.id(), outcome.reason());
            }
        }

        stateStore.save(new PlaylistDailyImportStateStore.State(now.toString(), List.copyOf(pending)));
        log.info("每日歌单导入结束：命中 {} 个，成功 {} 个，未完成 {} 个，待办清单剩 {} 个",
                candidates.size(), imported, failed, pending.size());
        return new DailyRunResult(playlists.size(), candidates.size(), imported, failed, pending.size(),
                cutoff, candidateIds(candidates), List.copyOf(pending));
    }

    /**
     * 预览：只列出命中的歌单，<b>不触发导入、不改状态</b>。
     */
    public Preview preview() {
        Instant now = Instant.now();
        PlaylistDailyImportStateStore.State state = stateStore.read();
        List<CloudMusicUserPlaylistClient.UserPlaylist> playlists = playlistClient.fetchAllPlaylists(uid);
        long cutoff = computeCutoff(now, state.lastCheckAt(), windowHours);
        Set<Long> validPending = validPending(playlists, state.pending());
        List<CloudMusicUserPlaylistClient.UserPlaylist> candidates =
                selectCandidates(playlists, cutoff, excludedIds, validPending);
        List<PreviewItem> items = new ArrayList<>();
        for (CloudMusicUserPlaylistClient.UserPlaylist playlist : candidates) {
            items.add(new PreviewItem(playlist.id(), playlist.name(), playlist.trackCount(),
                    playlist.lastChangedAt(), validPending.contains(playlist.id())));
        }
        return new Preview(playlists.size(), candidates.size(), cutoff, items,
                List.copyOf(excludedIds), List.copyOf(validPending));
    }

    /** 当前是否有导入在跑（供状态查询用） */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * 导入单个歌单：直接消费 {@link PlaylistImportJob} 的事件流。
     *
     * <p>事件口径沿用既有实现：{@code success} / {@code skip} / {@code failed} / {@code error} /
     * {@code fatal} / {@code warn}，这里只做统计与判定，不改事件名与文案。
     */
    private ImportOutcome importPlaylist(CloudMusicUserPlaylistClient.UserPlaylist playlist, Duration timeout) {
        List<ServerSentEvent<String>> events;
        try {
            events = importJob.run(playlist.id()).collectList().block(timeout);
        } catch (RuntimeException e) {
            log.error("歌单 {} 的每日导入异常终止（进度文件保留，下一轮从断点续传）: {}",
                    playlist.id(), e.getMessage(), e);
            return ImportOutcome.failure("异常终止: " + e.getMessage());
        }
        if (events == null || events.isEmpty()) {
            log.warn("歌单 {} 的每日导入没有返回任何事件", playlist.id());
            return ImportOutcome.failure("无返回事件");
        }

        int success = 0;
        int skip = 0;
        int failedEvents = 0;
        int errorEvents = 0;
        int fatal = 0;
        boolean busy = false;
        for (ServerSentEvent<String> event : events) {
            String type = event.event() == null ? "" : event.event();
            String data = event.data();
            switch (type) {
                case "success" -> success++;
                case "skip" -> skip++;
                case "failed" -> failedEvents++;
                case "error" -> errorEvents++;
                case "fatal" -> fatal++;
                case "warn" -> {
                    if (data != null && data.contains("正在导入")) {
                        busy = true;
                    }
                }
                default -> {
                }
            }
            log.info("[每日导入][歌单 {}][{}] {}", playlist.id(), type, data);
        }

        if (busy) {
            return ImportOutcome.failure("该歌单正在被其它导入占用，本轮跳过");
        }
        if (fatal > 0) {
            return ImportOutcome.failure("导入流中止（fatal）");
        }
        PlaylistProgressStore.PlaylistProgress progress = progressStore.read(playlist.id());
        if (needsRetry(progress, insertRetryBudget)) {
            return ImportOutcome.failure("仍有 " + progress.failedAlbums().size()
                    + " 个专辑待补导（transient / insert 未超预算）");
        }
        if (!progress.failedAlbums().isEmpty()) {
            // 只剩 permanent 失败：上游明确没有这个专辑，谁也不会再重试它，
            // 不该让整个歌单天天重新导入一遍
            log.info("歌单 {} 只剩 {} 条 permanent 失败（上游没有这些专辑），不再重复导入该歌单",
                    playlist.id(), progress.failedAlbums().size());
        }
        log.info("歌单 {} 导入完成：成功 {}，跳过 {}，失败事件 {}，入库异常 {}",
                playlist.id(), success, skip, failedEvents, errorEvents);
        return ImportOutcome.success(success, skip, failedEvents + errorEvents);
    }

    /**
     * 计算时间窗起点（毫秒）。
     *
     * <p>默认窗口 = now - windowHours；若上次检查时间更早（服务停机 / 调度没跑成），
     * 窗口自动扩到「上次检查时间」，把漏跑的时段补回来。两者取更早的那个 = 更宽的窗口。
     */
    public static long computeCutoff(Instant now, String lastCheckAt, int windowHours) {
        long base = now.minus(Duration.ofHours(Math.max(1, windowHours))).toEpochMilli();
        if (lastCheckAt == null || lastCheckAt.isBlank()) {
            return base;
        }
        try {
            long last = Instant.parse(lastCheckAt).toEpochMilli();
            return Math.min(base, last);
        } catch (RuntimeException e) {
            log.warn("上次检查时间无法解析（{}），按 {} 小时窗口计算", lastCheckAt, windowHours);
            return base;
        }
    }

    /**
     * 选出本轮要导入的歌单。
     *
     * <p>规则：时间窗内的歌单 + 待办清单里的歌单（即便已滑出时间窗），
     * 排除名单里的歌单一律不要；按最后变动时间倒序（先导最近变动的）。
     */
    public static List<CloudMusicUserPlaylistClient.UserPlaylist> selectCandidates(
            List<CloudMusicUserPlaylistClient.UserPlaylist> playlists,
            long cutoffEpochMs,
            Set<Long> excludedIds,
            Collection<Long> pendingIds) {

        Set<Long> excluded = excludedIds == null ? Set.of() : excludedIds;
        Set<Long> pending = pendingIds == null ? Set.of() : new HashSet<>(pendingIds);
        List<CloudMusicUserPlaylistClient.UserPlaylist> candidates = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        for (CloudMusicUserPlaylistClient.UserPlaylist playlist : playlists) {
            if (playlist == null || !seen.add(playlist.id())) {
                continue;
            }
            if (excluded.contains(playlist.id())) {
                continue;
            }
            boolean inWindow = playlist.lastChangedAt() >= cutoffEpochMs;
            if (inWindow || pending.contains(playlist.id())) {
                candidates.add(playlist);
            }
        }
        candidates.sort(Comparator.comparingLong(CloudMusicUserPlaylistClient.UserPlaylist::lastChangedAt).reversed());
        return candidates;
    }

    /**
     * 这个歌单还需要再导入吗？
     *
     * <p>判定只看「还有可能补导成功」的条目：
     * <ul>
     *   <li>{@code transient}（上游超时 / IO）：导入流水位不越过它，再导一次才会重试 ⇒ 要留；</li>
     *   <li>{@code insert}（入库等异常）且未超自动补导预算：定时扫描会补导 ⇒ 要留；</li>
     *   <li>{@code permanent}（上游明确没有这个专辑）：谁也不会重试它 ⇒ 不留，
     *       否则这个歌单会被天天重新导入一遍，永远停不下来。</li>
     * </ul>
     */
    public static boolean needsRetry(PlaylistProgressStore.PlaylistProgress progress, int insertRetryBudget) {
        if (progress == null) {
            return false;
        }
        for (PlaylistProgressStore.FailedAlbum entry : progress.failedAlbums()) {
            if (PlaylistProgressStore.TYPE_TRANSIENT.equals(entry.type())) {
                return true;
            }
            if (PlaylistProgressStore.TYPE_INSERT.equals(entry.type()) && entry.attempts() < insertRetryBudget) {
                return true;
            }
        }
        return false;
    }

    /**
     * 待办清单清洗：排除名单里的、上游已经没有的歌单直接移出待办（否则永远重试一个导不了的歌单）。
     */
    private Set<Long> validPending(List<CloudMusicUserPlaylistClient.UserPlaylist> playlists, List<Long> pending) {
        Set<Long> existing = new HashSet<>();
        for (CloudMusicUserPlaylistClient.UserPlaylist playlist : playlists) {
            existing.add(playlist.id());
        }
        Set<Long> valid = new LinkedHashSet<>();
        for (Long id : pending) {
            if (excludedIds.contains(id)) {
                log.info("待办歌单 {} 在排除名单里，移出待办清单", id);
                continue;
            }
            if (!existing.contains(id)) {
                log.info("待办歌单 {} 已不在上游列表里，移出待办清单", id);
                continue;
            }
            valid.add(id);
        }
        return valid;
    }

    private static List<Long> candidateIds(List<CloudMusicUserPlaylistClient.UserPlaylist> candidates) {
        return candidates.stream().map(CloudMusicUserPlaylistClient.UserPlaylist::id).toList();
    }

    /** 解析排除名单：逗号分隔，忽略非法项。 */
    private static Set<Long> parseIds(String raw) {
        Set<Long> ids = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return ids;
        }
        for (String part : raw.split(",")) {
            String value = part.trim();
            if (value.isEmpty()) {
                continue;
            }
            try {
                ids.add(Long.parseLong(value));
            } catch (NumberFormatException e) {
                log.warn("排除名单里的 {} 不是合法数字，忽略", value);
            }
        }
        return ids;
    }

    @Override
    public void close() {
        worker.shutdownNow();
    }

    /**
     * 一轮执行的结果。
     *
     * @param totalPlaylists 上游歌单总数
     * @param candidateCount 命中并进入导入的歌单数
     * @param importedCount  导入成功的歌单数
     * @param failedCount    未完成的歌单数
     * @param pendingCount   待办清单长度
     * @param cutoffEpochMs  本轮时间窗起点（毫秒）
     * @param candidateIds   命中的歌单 ID（按最后变动时间倒序）
     * @param pendingIds     待办清单里的歌单 ID
     */
    public record DailyRunResult(int totalPlaylists, int candidateCount, int importedCount,
                                 int failedCount, int pendingCount, long cutoffEpochMs,
                                 List<Long> candidateIds, List<Long> pendingIds) {
    }

    /**
     * 预览结果（不触发导入）。
     */
    public record Preview(int totalPlaylists, int candidateCount, long cutoffEpochMs,
                          List<PreviewItem> candidates, List<Long> excludedIds, List<Long> pendingIds) {
    }

    /**
     * 预览里的单个歌单。
     *
     * @param pending 该歌单是否来自待办清单（已滑出时间窗但仍未导完）
     */
    public record PreviewItem(long id, String name, int trackCount, long lastChangedAt, boolean pending) {
    }

    /**
     * 单个歌单的导入结果。
     */
    private record ImportOutcome(boolean success, int imported, int skipped, int failed, String reason) {

        static ImportOutcome success(int imported, int skipped, int failed) {
            return new ImportOutcome(true, imported, skipped, failed, null);
        }

        static ImportOutcome failure(String reason) {
            return new ImportOutcome(false, 0, 0, 0, reason);
        }
    }
}
