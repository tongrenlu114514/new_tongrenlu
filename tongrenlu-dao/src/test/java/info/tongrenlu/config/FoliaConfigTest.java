package info.tongrenlu.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Folia 地址拼装：{base}/?album={站内专辑ID}。
 *
 * <p>末尾斜杠可有可无，拼出来必须一样，否则会出现 `.../folia?album=1` 这种打不开的地址。
 */
class FoliaConfigTest {

    private FoliaConfig config(String baseUrl) {
        FoliaConfig config = new FoliaConfig();
        config.setBaseUrl(baseUrl);
        return config;
    }

    @Test
    void 专辑地址带查询参数() {
        assertThat(config("http://121.37.183.44/folia/").albumUrl(42L))
                .isEqualTo("http://121.37.183.44/folia/?album=42");
    }

    @Test
    void 末尾没有斜杠也拼成一样的地址() {
        assertThat(config("http://121.37.183.44/folia").albumUrl(42L))
                .isEqualTo("http://121.37.183.44/folia/?album=42");
    }

    @Test
    void 没有专辑ID时只给播放器首页() {
        assertThat(config("http://121.37.183.44/folia/").albumUrl(null))
                .isEqualTo("http://121.37.183.44/folia/");
    }
}
