package info.tongrenlu.support;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.core.env.MapPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 每日导入状态存储测试：能落盘、能读回、文件损坏时按空状态处理。
 */
class PlaylistDailyImportStateStoreTest {

    @Test
    void 状态可落盘并读回(@TempDir Path tempDir) {
        PlaylistDailyImportStateStore store = new PlaylistDailyImportStateStore(tempDir);
        store.save(new PlaylistDailyImportStateStore.State("2026-12-14T12:00:00Z", List.of(1L, 2L)));

        PlaylistDailyImportStateStore.State state = store.read();
        assertEquals("2026-12-14T12:00:00Z", state.lastCheckAt());
        assertEquals(List.of(1L, 2L), state.pending());
        assertTrue(Files.exists(store.stateFile()));
    }

    @Test
    void 状态文件不存在时返回空状态(@TempDir Path tempDir) {
        PlaylistDailyImportStateStore store = new PlaylistDailyImportStateStore(tempDir);
        assertEquals(PlaylistDailyImportStateStore.State.empty(), store.read());
    }

    @Test
    void 能被Spring容器正常注入(@TempDir Path tempDir) {
        // 状态存储有两个构造器（注入用 + 测试用），必须标注 @Autowired，
        // 否则 Spring 找不到默认构造器，应用启动即失败
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource(
                    "test", Map.of("app.playlist-daily-import.state-dir", tempDir.toString())));
            context.register(PropertySourcesPlaceholderConfigurer.class);
            context.register(PlaylistDailyImportStateStore.class);
            context.refresh();

            PlaylistDailyImportStateStore store = context.getBean(PlaylistDailyImportStateStore.class);
            assertEquals(tempDir.toAbsolutePath().normalize(), store.getStateDir());
        }
    }

    @Test
    void 状态文件损坏时按空状态处理(@TempDir Path tempDir) throws Exception {
        PlaylistDailyImportStateStore store = new PlaylistDailyImportStateStore(tempDir);
        Files.createDirectories(tempDir);
        Files.writeString(store.stateFile(), "这不是 JSON");

        assertEquals(PlaylistDailyImportStateStore.State.empty(), store.read());
    }
}
