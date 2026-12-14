package info.tongrenlu;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 每日歌单导入的管理端点（供部署后自检与手动触发）。
 *
 * <p>本模块所有接口都受 HTTP Basic 认证保护（见 {@code app.basic-auth.*}）；
 * 定时任务本身是<b>进程内</b>调用导入引擎，不经过这些端点，因此不涉及鉴权。
 */
@RestController
@RequestMapping("/playlist/daily-import")
@Slf4j
public class AdminPlaylistDailyImportController {

    private final PlaylistDailyImportJob job;

    public AdminPlaylistDailyImportController(PlaylistDailyImportJob job) {
        this.job = job;
    }

    /**
     * 预览：列出本轮会导入哪些歌单（最近 24 小时内更新过的），不触发导入、不改状态。
     */
    @GetMapping("/preview")
    public ResponseEntity<Map<String, Object>> preview() {
        try {
            PlaylistDailyImportJob.Preview preview = job.preview();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("totalPlaylists", preview.totalPlaylists());
            body.put("candidateCount", preview.candidateCount());
            body.put("windowStartEpochMs", preview.cutoffEpochMs());
            body.put("excludedIds", preview.excludedIds());
            body.put("pendingIds", preview.pendingIds());
            body.put("candidates", preview.candidates());
            return ResponseEntity.ok(body);
        } catch (RuntimeException e) {
            log.error("预览每日导入命中歌单失败: {}", e.getMessage(), e);
            return ResponseEntity.status(500)
                    .body(Map.of("success", false, "message", "预览失败: " + e.getMessage()));
        }
    }

    /**
     * 手动触发一轮（后台执行，立即返回）。上一轮还在跑时不会并发跑第二轮。
     */
    @GetMapping("/run")
    public ResponseEntity<Map<String, Object>> run() {
        boolean started = job.triggerAsync("手动触发");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("started", started);
        body.put("message", started ? "已触发，后台执行中" : "上一轮还在执行中，本次未触发");
        return ResponseEntity.ok(body);
    }
}
