package com.zeqi.application.ai;

import com.zeqi.application.ai.AiRoutingModels.*;
import com.zeqi.application.ai.controller.AiProviderRoutingController;
import com.zeqi.application.ai.service.AiRouteResolverService;
import com.zeqi.application.ai.service.AiTokenUsageService;
import com.zeqi.application.controller.ConfigController;
import com.zeqi.application.entity.ConfigEntity;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.ConfigService;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AiProviderRoutingControllerTest {

    @Test
    void routingControllerHasNoWildcardCrossOriginAndEnforcesLocalAccessGuard() {
        assertNull(AiProviderRoutingController.class.getAnnotation(CrossOrigin.class),
                "AiProviderRoutingController 严禁标注 @CrossOrigin(origins = \"*\")");

        AiRouteResolverService resolver = mock(AiRouteResolverService.class);
        AiTokenUsageService usage = mock(AiTokenUsageService.class);
        AiService aiService = mock(AiService.class);
        AiProviderRoutingController controller = new AiProviderRoutingController(resolver, usage, aiService);

        MockHttpServletRequest remoteReq = new MockHttpServletRequest("GET", "/api/ai/routing/overview");
        remoteReq.setServerName("192.168.1.50");
        remoteReq.setRemoteAddr("192.168.1.99");

        ResponseStatusException forbidden = assertThrows(ResponseStatusException.class,
                () -> controller.getOverview(remoteReq));
        assertEquals(403, forbidden.getStatusCode().value());

        MockHttpServletRequest localReq = new MockHttpServletRequest("GET", "/api/ai/routing/overview");
        localReq.setServerName("127.0.0.1");
        localReq.setRemoteAddr("127.0.0.1");
        when(resolver.listProviderSummaries()).thenReturn(List.of(
                ProviderSummaryDto.builder()
                        .id("primary")
                        .name("DeepSeek")
                        .apiKeyMasked("sk-****9a2f")
                        .hasApiKey(true)
                        .build()
        ));
        when(resolver.listVisibleSceneRoutes()).thenReturn(List.of());
        when(resolver.getPresets()).thenReturn(List.of());
        when(resolver.isAnyConfigured()).thenReturn(true);

        ResponseEntity<Map<String, Object>> ok = controller.getOverview(localReq);
        assertEquals(200, ok.getStatusCode().value());
        assertEquals(Boolean.TRUE, ok.getBody().get("success"));
        assertFalse(String.valueOf(ok.getBody()).contains("sk-real-secret"));
    }

    @Test
    void legacyConfigControllerMasksApiKeyInAllEndpoints() {
        ConfigService configService = mock(ConfigService.class);
        Map<String, String> all = new HashMap<>();
        all.put("BASE_URL", "https://api.deepseek.com/v1");
        all.put("API_KEY", "sk-super-secret-plaintext-8899");
        all.put("MODEL", "deepseek-chat");
        when(configService.getAllConfigsAsMap()).thenReturn(all);

        ConfigEntity keyEntity = new ConfigEntity();
        keyEntity.setId(1L);
        keyEntity.setConfigKey("API_KEY");
        keyEntity.setConfigValue("sk-super-secret-plaintext-8899");
        when(configService.getConfigByKey("API_KEY")).thenReturn(keyEntity);

        ConfigController controller = new ConfigController();
        ReflectionTestUtils.setField(controller, "configService", configService);

        ResponseEntity<Map<String, Object>> allResp = controller.getAllConfigs();
        assertEquals(200, allResp.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, String> data = (Map<String, String>) allResp.getBody().get("data");
        assertFalse(data.containsKey("API_KEY"), "GET /api/config 严禁回传明文 API_KEY");
        assertEquals("sk-****8899", data.get("API_KEY_MASKED"));
        assertEquals("true", data.get("HAS_API_KEY"));
        assertFalse(String.valueOf(allResp.getBody()).contains("sk-super-secret-plaintext-8899"));

        ResponseEntity<Map<String, Object>> singleResp = controller.getConfigByKey("API_KEY");
        assertEquals(200, singleResp.getStatusCode().value());
        ConfigEntity returned = (ConfigEntity) singleResp.getBody().get("data");
        assertEquals("sk-****8899", returned.getConfigValue());
        assertNotEquals("sk-super-secret-plaintext-8899", returned.getConfigValue());
    }
}
