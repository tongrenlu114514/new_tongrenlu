package info.tongrenlu;

import info.tongrenlu.support.CloudMusicUserPlaylistClient;
import info.tongrenlu.support.PlaylistDailyImportStateStore;
import info.tongrenlu.support.PlaylistProgressStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 每日歌单导入的判定逻辑测试。
 *
 * <p>重点覆盖三件事：① 时间窗起点的计算（漏跑一轮要把窗口补宽）；
 * ② 命中歌单的筛选（时间窗内 + 待办清单，排除名单必须挡住）；
 * ③ 排除名单在真实执行路径上也确实不会被导入。
 */
class PlaylistDailyImportJobTest {

    private static final long UID = 1680858399L;
    private static final long EXCLUDED_ID = 8248011702L;
    private static final long NOW = 1_767_000_000_000L;

    private static CloudMusicUserPlaylistClient.UserPlaylist playlist(long id, long lastChangedAt) {
        // 只给 trackUpdateTime 变动：updateTime 保持 0，模拟「加曲不改歌单元信息」的真实情况
        return new CloudMusicUserPlaylistClient.UserPlaylist(id, "歌单" + id, 100, 0L, lastChangedAt, 0L);
    }

    private static ServerSentEvent<String> event(String type, String data) {
        return ServerSentEvent.<String>builder().event(type).data(data).build();
    }

    @Test
    void 首次运行按配置窗口计算起点() {
        Instant now = Instant.ofEpochMilli(NOW);
        long cutoff = PlaylistDailyImportJob.computeCutoff(now, null, 24);
        assertEquals(now.minus(Duration.ofHours(24)).toEpochMilli(), cutoff);
    }

    @Test
    void 漏跑一轮时窗口自动补宽到上次检查时间() {
        Instant now = Instant.ofEpochMilli(NOW);
        String lastCheckAt = now.minus(Duration.ofDays(3)).toString();
        long cutoff = PlaylistDailyImportJob.computeCutoff(now, lastCheckAt, 24);
        // 起点 = 上次检查时间（比 24 小时更早 ⇒ 窗口更宽），中间三天的更新不会漏
        assertEquals(Instant.parse(lastCheckAt).toEpochMilli(), cutoff);
    }

    @Test
    void 上一轮刚跑过时仍按24小时窗口() {
        Instant now = Instant.ofEpochMilli(NOW);
        String lastCheckAt = now.minus(Duration.ofHours(1)).toString();
        long cutoff = PlaylistDailyImportJob.computeCutoff(now, lastCheckAt, 24);
        assertEquals(now.minus(Duration.ofHours(24)).toEpochMilli(), cutoff);
    }

    @Test
    void 上次检查时间损坏时退回配置窗口() {
        Instant now = Instant.ofEpochMilli(NOW);
        long cutoff = PlaylistDailyImportJob.computeCutoff(now, "不是时间戳", 24);
        assertEquals(now.minus(Duration.ofHours(24)).toEpochMilli(), cutoff);
    }

    @Test
    void 只选时间窗内与待办清单里的歌单且排除名单挡在外面() {
        long cutoff = NOW - Duration.ofHours(24).toMillis();
        List<CloudMusicUserPlaylistClient.UserPlaylist> playlists = List.of(
                playlist(1L, NOW - Duration.ofHours(2).toMillis()),
                playlist(2L, NOW - Duration.ofHours(30).toMillis()),
                playlist(EXCLUDED_ID, NOW - Duration.ofHours(1).toMillis()),
                playlist(3L, NOW - Duration.ofHours(50).toMillis()));

        List<CloudMusicUserPlaylistClient.UserPlaylist> candidates = PlaylistDailyImportJob.selectCandidates(
                playlists, cutoff, Set.of(EXCLUDED_ID), List.of(3L));

        assertEquals(List.of(1L, 3L), candidates.stream().map(CloudMusicUserPlaylistClient.UserPlaylist::id).toList());
    }

    @Test
    void 命中歌单按最后变动时间倒序() {
        long cutoff = NOW - Duration.ofHours(24).toMillis();
        List<CloudMusicUserPlaylistClient.UserPlaylist> playlists = List.of(
                playlist(1L, NOW - Duration.ofHours(5).toMillis()),
                playlist(2L, NOW - Duration.ofHours(1).toMillis()),
                playlist(3L, NOW - Duration.ofHours(3).toMillis()));

        List<CloudMusicUserPlaylistClient.UserPlaylist> candidates = PlaylistDailyImportJob.selectCandidates(
                playlists, cutoff, Set.of(), List.of());

        assertEquals(List.of(2L, 3L, 1L), candidates.stream().map(CloudMusicUserPlaylistClient.UserPlaylist::id).toList());
    }

    @Test
    void 排除名单里的歌单不会被导入(@TempDir Path tempDir) {
        PlaylistImportJob importJob = mock(PlaylistImportJob.class);
        when(importJob.run(anyLong())).thenReturn(Flux.just(event("success", "ok")));
        CloudMusicUserPlaylistClient client = mock(CloudMusicUserPlaylistClient.class);
        long now = Instant.now().toEpochMilli();
        when(client.fetchAllPlaylists(UID)).thenReturn(List.of(
                playlist(EXCLUDED_ID, now),
                playlist(11L, now)));

        PlaylistDailyImportJob job = new PlaylistDailyImportJob(importJob, client,
                new PlaylistDailyImportStateStore(tempDir.resolve("state")),
                new PlaylistProgressStore(tempDir.resolve("progress")),
                UID, 24, 3, String.valueOf(EXCLUDED_ID), 240, true);

        PlaylistDailyImportJob.DailyRunResult result = job.runOnce();

        verify(importJob, never()).run(EXCLUDED_ID);
        verify(importJob).run(11L);
        assertEquals(1, result.candidateCount());
        assertEquals(1, result.importedCount());
    }

    @Test
    void 导入失败的歌单进待办清单下一轮重试(@TempDir Path tempDir) {
        PlaylistImportJob importJob = mock(PlaylistImportJob.class);
        when(importJob.run(anyLong())).thenReturn(Flux.just(event("fatal", "上游故障")));
        CloudMusicUserPlaylistClient client = mock(CloudMusicUserPlaylistClient.class);
        when(client.fetchAllPlaylists(UID)).thenReturn(List.of(playlist(21L, Instant.now().toEpochMilli())));

        PlaylistDailyImportStateStore stateStore = new PlaylistDailyImportStateStore(tempDir.resolve("state"));
        PlaylistDailyImportJob job = new PlaylistDailyImportJob(importJob, client, stateStore,
                new PlaylistProgressStore(tempDir.resolve("progress")),
                UID, 24, 3, String.valueOf(EXCLUDED_ID), 240, true);

        PlaylistDailyImportJob.DailyRunResult result = job.runOnce();

        assertEquals(1, result.failedCount());
        assertEquals(List.of(21L), result.pendingIds());
        // 状态已落盘：检查时间推进，待办清单保留
        PlaylistDailyImportStateStore.State state = stateStore.read();
        assertEquals(List.of(21L), state.pending());
        assertTrue(state.lastCheckAt() != null && !state.lastCheckAt().isBlank());
    }

    @Test
    void 歌单被其它导入占用时保留在待办清单(@TempDir Path tempDir) {
        PlaylistImportJob importJob = mock(PlaylistImportJob.class);
        when(importJob.run(anyLong())).thenReturn(Flux.just(
                event("warn", "歌单 31 正在导入或补导中，本次导入请求已跳过")));
        CloudMusicUserPlaylistClient client = mock(CloudMusicUserPlaylistClient.class);
        when(client.fetchAllPlaylists(UID)).thenReturn(List.of(playlist(31L, Instant.now().toEpochMilli())));

        PlaylistDailyImportJob job = new PlaylistDailyImportJob(importJob, client,
                new PlaylistDailyImportStateStore(tempDir.resolve("state")),
                new PlaylistProgressStore(tempDir.resolve("progress")),
                UID, 24, 3, String.valueOf(EXCLUDED_ID), 240, true);

        PlaylistDailyImportJob.DailyRunResult result = job.runOnce();

        assertEquals(List.of(31L), result.pendingIds());
    }

    @Test
    void 待办清单里的歌单即便滑出时间窗也会重试(@TempDir Path tempDir) {
        PlaylistImportJob importJob = mock(PlaylistImportJob.class);
        when(importJob.run(anyLong())).thenReturn(Flux.just(event("success", "ok")));
        CloudMusicUserPlaylistClient client = mock(CloudMusicUserPlaylistClient.class);
        // 41 号歌单三天前就改过，早就滑出 24 小时窗口，但它还在待办清单里
        long now = Instant.now().toEpochMilli();
        when(client.fetchAllPlaylists(UID)).thenReturn(List.of(playlist(41L, now - Duration.ofDays(3).toMillis())));

        PlaylistDailyImportStateStore stateStore = new PlaylistDailyImportStateStore(tempDir.resolve("state"));
        stateStore.save(new PlaylistDailyImportStateStore.State(
                Instant.ofEpochMilli(now).minus(Duration.ofDays(1)).toString(), List.of(41L)));

        PlaylistDailyImportJob job = new PlaylistDailyImportJob(importJob, client, stateStore,
                new PlaylistProgressStore(tempDir.resolve("progress")),
                UID, 24, 3, String.valueOf(EXCLUDED_ID), 240, true);

        PlaylistDailyImportJob.DailyRunResult result = job.runOnce();

        verify(importJob).run(41L);
        assertEquals(List.of(41L), result.candidateIds());
        assertTrue(result.pendingIds().isEmpty());
    }

    @Test
    void 中途失败时未完成的歌单留在待办清单(@TempDir Path tempDir) {
        PlaylistImportJob importJob = mock(PlaylistImportJob.class);
        when(importJob.run(anyLong())).thenAnswer(invocation -> {
            long id = invocation.getArgument(0);
            if (id == 22L) {
                throw new RuntimeException("上游崩了");
            }
            return Flux.just(event("success", "ok"));
        });
        CloudMusicUserPlaylistClient client = mock(CloudMusicUserPlaylistClient.class);
        long now = Instant.now().toEpochMilli();
        // 21 更新得更近，先导；22 后导并失败
        when(client.fetchAllPlaylists(UID)).thenReturn(List.of(
                playlist(21L, now),
                playlist(22L, now - 1000)));

        PlaylistDailyImportStateStore stateStore = new PlaylistDailyImportStateStore(tempDir.resolve("state"));
        PlaylistDailyImportJob job = new PlaylistDailyImportJob(importJob, client, stateStore,
                new PlaylistProgressStore(tempDir.resolve("progress")),
                UID, 24, 3, String.valueOf(EXCLUDED_ID), 240, true);

        PlaylistDailyImportJob.DailyRunResult result = job.runOnce();

        // 成功的 21 移出待办，失败的 22 留下
        assertEquals(List.of(22L), result.pendingIds());
        assertEquals(List.of(22L), stateStore.read().pending());
    }

    @Test
    void 只剩permanent失败的歌单不再天天重复导入(@TempDir Path tempDir) {
        PlaylistImportJob importJob = mock(PlaylistImportJob.class);
        when(importJob.run(anyLong())).thenReturn(Flux.just(event("success", "ok")));
        CloudMusicUserPlaylistClient client = mock(CloudMusicUserPlaylistClient.class);
        when(client.fetchAllPlaylists(UID)).thenReturn(List.of(playlist(41L, Instant.now().toEpochMilli())));

        PlaylistProgressStore progressStore = new PlaylistProgressStore(tempDir.resolve("progress"));
        // permanent = 上游明确没有这个专辑，谁也不会再重试它
        progressStore.markFailed(41L, 999L, PlaylistProgressStore.TYPE_PERMANENT, "上游返回 code=404", 0);

        PlaylistDailyImportJob job = new PlaylistDailyImportJob(importJob, client,
                new PlaylistDailyImportStateStore(tempDir.resolve("state")),
                progressStore, UID, 24, 3, String.valueOf(EXCLUDED_ID), 240, true);

        PlaylistDailyImportJob.DailyRunResult result = job.runOnce();

        assertEquals(1, result.importedCount());
        assertTrue(result.pendingIds().isEmpty());
    }

    @Test
    void transient失败的歌单留在待办清单等重试(@TempDir Path tempDir) {
        PlaylistImportJob importJob = mock(PlaylistImportJob.class);
        when(importJob.run(anyLong())).thenReturn(Flux.just(event("success", "ok")));
        CloudMusicUserPlaylistClient client = mock(CloudMusicUserPlaylistClient.class);
        when(client.fetchAllPlaylists(UID)).thenReturn(List.of(playlist(51L, Instant.now().toEpochMilli())));

        PlaylistProgressStore progressStore = new PlaylistProgressStore(tempDir.resolve("progress"));
        // transient = 上游超时，导入流水位不越过它，再导一次才会重试
        progressStore.markFailed(51L, 888L, PlaylistProgressStore.TYPE_TRANSIENT, "上游超时", 0);

        PlaylistDailyImportJob job = new PlaylistDailyImportJob(importJob, client,
                new PlaylistDailyImportStateStore(tempDir.resolve("state")),
                progressStore, UID, 24, 3, String.valueOf(EXCLUDED_ID), 240, true);

        PlaylistDailyImportJob.DailyRunResult result = job.runOnce();

        assertEquals(0, result.importedCount());
        assertEquals(List.of(51L), result.pendingIds());
    }

    @Test
    void 定时表达式与时区可被Spring解析() throws Exception {
        Scheduled scheduled = PlaylistDailyImportJob.class.getMethod("scheduledRun").getAnnotation(Scheduled.class);
        assertNotNull(scheduled);

        String raw = scheduled.cron();
        String cron = raw.substring(raw.indexOf(':') + 1, raw.lastIndexOf('}'));
        assertEquals("0 0 20 * * ?", cron);
        assertDoesNotThrow(() -> CronExpression.parse(cron));
        assertTrue(scheduled.zone().contains("Asia/Shanghai"));
    }

    @Test
    void 拉取失败时不推进检查时间(@TempDir Path tempDir) {
        PlaylistImportJob importJob = mock(PlaylistImportJob.class);
        CloudMusicUserPlaylistClient client = mock(CloudMusicUserPlaylistClient.class);
        when(client.fetchAllPlaylists(UID)).thenThrow(new info.tongrenlu.support.CloudMusicRequestException("上游超时", null));

        PlaylistDailyImportStateStore stateStore = new PlaylistDailyImportStateStore(tempDir.resolve("state"));
        PlaylistDailyImportJob job = new PlaylistDailyImportJob(importJob, client, stateStore,
                new PlaylistProgressStore(tempDir.resolve("progress")),
                UID, 24, 3, String.valueOf(EXCLUDED_ID), 240, true);

        job.runOnce();

        assertFalse(stateStore.stateFile().toFile().exists());
        verify(importJob, never()).run(anyLong());
    }
}
