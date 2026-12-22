package com.admin.config;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

class WebSocketConfigTest {

    @Test
    void allowsEncryptedActiveServiceSnapshotsAboveTomcatDefault() {
        WebSocketConfig config = new WebSocketConfig(
                mock(WebSocketInterceptor.class), mock(PanelOriginPolicy.class));

        ServletServerContainerFactoryBean container = config.webSocketContainerFactory();

        assertEquals(256 * 1024, ReflectionTestUtils.getField(container, "maxTextMessageBufferSize"));
    }
}
