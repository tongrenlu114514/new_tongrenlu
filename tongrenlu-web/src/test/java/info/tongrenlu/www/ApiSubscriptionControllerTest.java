package info.tongrenlu.www;

import info.tongrenlu.domain.SubscriberBean;
import info.tongrenlu.push.PushProperties;
import info.tongrenlu.push.RsaKeyProtector;
import info.tongrenlu.push.SubscriptionNotifier;
import info.tongrenlu.service.SubscriberService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.MGF1ParameterSpec;
import java.util.Base64;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 订阅接口测试：SendKey 格式校验、推送不可用时的拒绝、确认推送、限流、
 * 以及传输加密（RSA 开启时只收密文）。
 */
class ApiSubscriptionControllerTest {

    private static final String KEY = "sctp123456tAbCdEfGhIjKlMnOpQrSt";

    private SubscriberService subscriberService;
    private SubscriptionNotifier subscriptionNotifier;
    private ApiSubscriptionController controller;
    private HttpServletRequest request;

    @BeforeEach
    void setUp() {
        subscriberService = mock(SubscriberService.class);
        subscriptionNotifier = mock(SubscriptionNotifier.class);
        request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn("203.0.113.7");
        // 默认：未配置私钥（开发模式，接收未加密的 SendKey）
        controller = new ApiSubscriptionController(subscriberService, subscriptionNotifier,
                new RsaKeyProtector(new PushProperties()));
    }

    @Test
    void SendKey格式不对直接拒绝() {
        ResponseEntity<Map<String, Object>> response =
                controller.subscribe(new ApiSubscriptionController.SubscribeRequest("not-a-key"), request);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        verify(subscriberService, never()).subscribe(anyString());
    }

    @Test
    void 推送服务不可用时拒绝订阅而不是假成功() {
        when(subscriptionNotifier.isPushAvailable()).thenReturn(false);

        ResponseEntity<Map<String, Object>> response =
                controller.subscribe(new ApiSubscriptionController.SubscribeRequest(KEY), request);

        assertThat(response.getStatusCode().value()).isEqualTo(503);
        assertThat(response.getBody()).containsEntry("success", false);
        verify(subscriberService, never()).subscribe(anyString());
    }

    @Test
    void 正常订阅会推一条确认消息() {
        when(subscriptionNotifier.isPushAvailable()).thenReturn(true);
        SubscriberBean subscriber = new SubscriberBean();
        subscriber.setKeyMask("sctp12***QrSt");
        subscriber.setToken("token-123");
        when(subscriberService.subscribe(KEY))
                .thenReturn(new SubscriberService.SubscribeResult(subscriber, true, false));
        when(subscriptionNotifier.sendConfirmPush(KEY, "token-123")).thenReturn(true);

        ResponseEntity<Map<String, Object>> response =
                controller.subscribe(new ApiSubscriptionController.SubscribeRequest(KEY), request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("success", true);
        verify(subscriptionNotifier).sendConfirmPush(KEY, "token-123");
    }

    @Test
    void 确认消息推送失败时如实告诉访客() {
        when(subscriptionNotifier.isPushAvailable()).thenReturn(true);
        SubscriberBean subscriber = new SubscriberBean();
        subscriber.setToken("token-123");
        when(subscriberService.subscribe(KEY))
                .thenReturn(new SubscriberService.SubscribeResult(subscriber, true, false));
        when(subscriptionNotifier.sendConfirmPush(KEY, "token-123")).thenReturn(false);

        ResponseEntity<Map<String, Object>> response =
                controller.subscribe(new ApiSubscriptionController.SubscribeRequest(KEY), request);

        assertThat(response.getStatusCode().value()).isEqualTo(502);
        assertThat(response.getBody()).containsEntry("success", false);
    }

    @Test
    void 已订阅的SendKey不再重复推确认消息() {
        when(subscriptionNotifier.isPushAvailable()).thenReturn(true);
        SubscriberBean subscriber = new SubscriberBean();
        subscriber.setToken("token-123");
        when(subscriberService.subscribe(KEY))
                .thenReturn(new SubscriberService.SubscribeResult(subscriber, false, true));

        ResponseEntity<Map<String, Object>> response =
                controller.subscribe(new ApiSubscriptionController.SubscribeRequest(KEY), request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(subscriptionNotifier, never()).sendConfirmPush(anyString(), anyString());
    }

    @Test
    void 同一IP提交过多会被限流() {
        when(subscriptionNotifier.isPushAvailable()).thenReturn(true);
        SubscriberBean subscriber = new SubscriberBean();
        subscriber.setToken("token-123");
        when(subscriberService.subscribe(KEY))
                .thenReturn(new SubscriberService.SubscribeResult(subscriber, true, false));
        when(subscriptionNotifier.sendConfirmPush(KEY, "token-123")).thenReturn(true);

        for (int i = 0; i < 10; i++) {
            assertThat(controller.subscribe(new ApiSubscriptionController.SubscribeRequest(KEY), request)
                    .getStatusCode().value()).isEqualTo(200);
        }

        ResponseEntity<Map<String, Object>> blocked =
                controller.subscribe(new ApiSubscriptionController.SubscribeRequest(KEY), request);

        assertThat(blocked.getStatusCode().value()).isEqualTo(429);
        assertThat(blocked.getBody()).containsEntry("success", false);
    }

    @Test
    void 状态查询过多会被限流() {
        for (int i = 0; i < 60; i++) {
            assertThat(controller.status("token-123", request).getStatusCode().value()).isEqualTo(200);
        }

        assertThat(controller.status("token-123", request).getStatusCode().value()).isEqualTo(429);
    }

    @Test
    void 按令牌查状态() {
        SubscriberBean subscriber = new SubscriberBean();
        subscriber.setStatus(SubscriberService.STATUS_ACTIVE);
        when(subscriberService.findByToken("token-123")).thenReturn(java.util.Optional.of(subscriber));

        ResponseEntity<Map<String, Object>> response = controller.status("token-123", request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("subscribed", true);
    }

    // ── 传输加密 ──────────────────────────────────────────────

    @Test
    void 没配私钥时配置接口说不加密() {
        ResponseEntity<Map<String, Object>> response = controller.config();

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        assertThat(response.getBody()).containsEntry("rsa", false);
    }

    @Test
    void 配了私钥时配置接口下发公钥() throws Exception {
        RsaKeyProtector protector = protectorWithKey();
        ApiSubscriptionController rsaController =
                new ApiSubscriptionController(subscriberService, subscriptionNotifier, protector);

        ResponseEntity<Map<String, Object>> response = rsaController.config();

        assertThat(response.getBody()).containsEntry("rsa", true);
        assertThat((String) response.getBody().get("publicKey")).isNotBlank();
    }

    @Test
    void 开启RSA后明文提交被拒绝() throws Exception {
        ApiSubscriptionController rsaController =
                new ApiSubscriptionController(subscriberService, subscriptionNotifier, protectorWithKey());
        when(subscriptionNotifier.isPushAvailable()).thenReturn(true);

        ResponseEntity<Map<String, Object>> response =
                rsaController.subscribe(new ApiSubscriptionController.SubscribeRequest(KEY), request);

        assertThat(response.getStatusCode().value()).isEqualTo(400);
        verify(subscriberService, never()).subscribe(anyString());
    }

    @Test
    void 开启RSA后密文提交能解出SendKey并订阅() throws Exception {
        KeyPair keyPair = keyPair();
        ApiSubscriptionController rsaController =
                new ApiSubscriptionController(subscriberService, subscriptionNotifier, protectorWithKey());
        when(subscriptionNotifier.isPushAvailable()).thenReturn(true);
        SubscriberBean subscriber = new SubscriberBean();
        subscriber.setToken("token-123");
        when(subscriberService.subscribe(KEY))
                .thenReturn(new SubscriberService.SubscribeResult(subscriber, true, false));
        when(subscriptionNotifier.sendConfirmPush(eq(KEY), anyString())).thenReturn(true);

        ResponseEntity<Map<String, Object>> response = rsaController.subscribe(
                new ApiSubscriptionController.SubscribeRequest(oaepEncrypt(keyPair, KEY)), request);

        assertThat(response.getStatusCode().value()).isEqualTo(200);
        verify(subscriberService).subscribe(KEY);
        verify(subscriptionNotifier).sendConfirmPush(eq(KEY), eq("token-123"));
    }

    private KeyPair keyPair;

    private KeyPair keyPair() throws Exception {
        if (keyPair == null) {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            keyPair = generator.generateKeyPair();
        }
        return keyPair;
    }

    private RsaKeyProtector protectorWithKey() throws Exception {
        String body = Base64.getEncoder().encodeToString(keyPair().getPrivate().getEncoded());
        PushProperties properties = new PushProperties();
        properties.setRsaPrivateKey("-----BEGIN PRIVATE KEY-----\n" + body + "\n-----END PRIVATE KEY-----\n");
        return new RsaKeyProtector(properties);
    }

    private String oaepEncrypt(KeyPair pair, String plain) throws Exception {
        Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPPadding");
        OAEPParameterSpec spec = new OAEPParameterSpec("SHA-256", "MGF1",
                MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT);
        cipher.init(Cipher.ENCRYPT_MODE, pair.getPublic(), spec);
        return Base64.getEncoder().encodeToString(cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8)));
    }
}
