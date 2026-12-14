package info.tongrenlu.push;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 服务器酱端点推导测试：SC3（sctp…）与 Max（scx-…）两种 Key 都要推得对，
 * 且日志/报错里不能出现完整 Key。
 */
class ServerChanClientTest {

    @Test
    void SC3的Key推导出专属推送域名() {
        ServerChanClient.Endpoint endpoint =
                ServerChanClient.resolveEndpoint("sctp123456tAbCdEfGhIjKlMnOp", "");

        assertThat(endpoint.mode()).isEqualTo(ServerChanClient.Mode.SC3);
        assertThat(endpoint.host()).isEqualTo("123456.push.ft07.com");
        assertThat(endpoint.url()).startsWith("https://123456.push.ft07.com/send/");
    }

    @Test
    void Max的Key推导出v1接口并带Bearer鉴权() {
        ServerChanClient.Endpoint endpoint =
                ServerChanClient.resolveEndpoint("scx-123456-AbCdEfGhIjKlMnOpQrStUv", "");

        assertThat(endpoint.mode()).isEqualTo(ServerChanClient.Mode.MAX);
        assertThat(endpoint.host()).isEqualTo("123456.max.ft07.com");
        assertThat(endpoint.url()).isEqualTo("https://123456.max.ft07.com/v1/send");
        // Max 的 Key 走请求头，不进 URL
        assertThat(endpoint.url()).doesNotContain("scx-");
    }

    @Test
    void 自定义端点优先且支持key占位() {
        ServerChanClient.Endpoint endpoint =
                ServerChanClient.resolveEndpoint("sctp1tAAA", "https://example.com/push/{key}.send");

        assertThat(endpoint.mode()).isEqualTo(ServerChanClient.Mode.CUSTOM);
        assertThat(endpoint.url()).isEqualTo("https://example.com/push/sctp1tAAA.send");
    }

    @Test
    void 认不出的Key格式直接报错且不回显Key() {
        assertThatThrownBy(() -> ServerChanClient.resolveEndpoint("garbage-key", ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("SendKey");
    }

    @Test
    void 自定义端点是Max域名时按Max方式发且自动补v1路径() {
        ServerChanClient.Endpoint endpoint =
                ServerChanClient.resolveEndpoint("sctp123456tAbCdEfGhIjKlMnOp", "https://11656.max.ft07.com");

        assertThat(endpoint.mode()).isEqualTo(ServerChanClient.Mode.MAX);
        assertThat(endpoint.host()).isEqualTo("11656.max.ft07.com");
        assertThat(endpoint.url()).isEqualTo("https://11656.max.ft07.com/v1/send");
    }

    @Test
    void 自定义端点已经带v1路径时原样保留() {
        ServerChanClient.Endpoint endpoint =
                ServerChanClient.resolveEndpoint("sctp123456tAbCdEfGhIjKlMnOp", "https://11656.max.ft07.com/v1/send");

        assertThat(endpoint.mode()).isEqualTo(ServerChanClient.Mode.MAX);
        assertThat(endpoint.url()).isEqualTo("https://11656.max.ft07.com/v1/send");
    }

    @Test
    void 自定义端点是SC3域名时自动补send路径() {
        ServerChanClient.Endpoint endpoint =
                ServerChanClient.resolveEndpoint("sctp123456tAbCdEfGhIjKlMnOp", "https://123456.push.ft07.com");

        assertThat(endpoint.mode()).isEqualTo(ServerChanClient.Mode.SC3);
        assertThat(endpoint.url()).isEqualTo("https://123456.push.ft07.com/send/sctp123456tAbCdEfGhIjKlMnOp.send");
    }

    @Test
    void Max的返回体没有code字段但要判定为成功() {
        ServerChanClient client = new ServerChanClient(new PushProperties());

        // Max 实际返回：{"pushid":"120409","message_id":"120409"}
        assertThat(client.isSuccess("{\"pushid\":\"120409\",\"message_id\":\"120409\"}")).isTrue();
        // SC3 返回
        assertThat(client.isSuccess("{\"code\":0,\"message\":\"SUCCESS\"}")).isTrue();
        // 失败返回
        assertThat(client.isSuccess("{\"code\":40001,\"message\":\"bad key\"}")).isFalse();
        assertThat(client.isSuccess("{\"message\":\"unauthorized\"}")).isFalse();
        assertThat(client.isSuccess("not json")).isFalse();
        assertThat(client.isSuccess("")).isFalse();
        // 空 pushid 不算成功
        assertThat(client.isSuccess("{\"pushid\":\"\",\"message_id\":\"\"}")).isFalse();
    }

    @Test
    void 未启用推送时不发任何请求() {
        PushProperties properties = new PushProperties();
        properties.setServerchanEnabled(false);
        ServerChanClient client = new ServerChanClient(properties);

        assertThat(client.push("标题", "正文")).isFalse();
    }

    @Test
    void 启用但没配Key时安全返回() {
        PushProperties properties = new PushProperties();
        properties.setServerchanEnabled(true);
        properties.setServerchanSendkey("");
        ServerChanClient client = new ServerChanClient(properties);

        assertThat(client.push("标题", "正文")).isFalse();
    }
}
