package info.tongrenlu.support;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

/**
 * 每日歌单导入的状态存储。
 *
 * <p>状态只有两件事，但缺一不可：
 * <ol>
 *   <li><b>上次检查时间</b>：决定下一轮检查的时间窗起点。默认窗口是 24 小时，
 *       但如果上一轮因为服务停机等原因没跑，窗口要自动扩成「距上次检查到现在」，
 *       否则中间那几天的更新会被永久漏掉；</li>
 *   <li><b>未完成歌单清单</b>：命中但没导完（超时、被占用、失败清单非空）的歌单，
 *       下一轮无条件重试 —— 不能只靠时间窗兜底，歌单一旦滑出窗口就再也等不到了。</li>
 * </ol>
 *
 * <p>落盘格式：{@code {"lastCheckAt": "2026-12-14T12:00:00Z", "pending": [123, 456]}}，
 * 文件位置默认运行目录下的 {@code data/playlist_daily_import/daily_import_state.json}，
 * 可用 Spring 配置项 {@code app.playlist-daily-import.state-dir} 覆盖（绝对路径直接使用，
 * 相对路径按运行目录展开）。写文件先写临时文件再原子替换，避免进程被杀时留下半截 JSON。
 */
@Component
@Slf4j
public class PlaylistDailyImportStateStore {

    /** Spring 配置项：状态目录 */
    public static final String STATE_DIR_CONFIG = "app.playlist-daily-import.state-dir";

    /** 默认相对目录（相对运行目录） */
    public static final String DEFAULT_RELATIVE_DIR = "data/playlist_daily_import";

    private static final String FILE_NAME = "daily_import_state.json";

    private final Path stateDir;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @org.springframework.beans.factory.annotation.Autowired
    public PlaylistDailyImportStateStore(@Value("${app.playlist-daily-import.state-dir:}") String configuredDir) {
        this.stateDir = resolveDir(configuredDir);
    }

    public PlaylistDailyImportStateStore(Path stateDir) {
        this.stateDir = stateDir.toAbsolutePath().normalize();
    }

    public Path getStateDir() {
        return stateDir;
    }

    public Path stateFile() {
        return stateDir.resolve(FILE_NAME);
    }

    /**
     * 读取状态；文件不存在 / 损坏时返回空状态（当作「没检查过、没有待办」）。
     */
    public State read() {
        Path file = stateFile();
        if (!Files.exists(file)) {
            return State.empty();
        }
        try {
            State state = objectMapper.readValue(Files.readString(file, StandardCharsets.UTF_8), State.class);
            if (state == null) {
                return State.empty();
            }
            return state;
        } catch (IOException | RuntimeException e) {
            log.error("读取每日导入状态失败，按空状态处理: file={}, error={}", file, e.getMessage(), e);
            return State.empty();
        }
    }

    /**
     * 保存状态（原子写）。
     */
    public void save(State state) {
        Path file = stateFile();
        try {
            Files.createDirectories(stateDir);
            String json = objectMapper.writeValueAsString(state);
            Path temp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temp, json, StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            log.error("保存每日导入状态失败: file={}, error={}", file, e.getMessage(), e);
        }
    }

    /**
     * 解析状态目录：绝对路径直接使用，相对路径按运行目录展开，都为空时用默认相对目录。
     */
    public static Path resolveDir(String configured) {
        return PlaylistProgressStore.resolveDir(configured, System.getProperty("user.dir"));
    }

    /**
     * 每日导入状态。
     *
     * @param lastCheckAt 上次检查时间（ISO-8601），没检查过为 null
     * @param pending     未完成、下一轮要重试的歌单 ID
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record State(String lastCheckAt, List<Long> pending) {

        public State {
            pending = pending == null ? List.of() : List.copyOf(pending);
        }

        public static State empty() {
            return new State(null, List.of());
        }
    }
}
