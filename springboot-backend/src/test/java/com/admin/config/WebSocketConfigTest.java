package com.admin.config;

import jakarta.servlet.ServletContext;
import jakarta.websocket.server.ServerContainer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "flux.websocket.large-message-support-enabled=true")
class WebSocketConfigTest {

    @Autowired
    private ServletContext servletContext;

    @Test
    void configuresRealTomcatContainerForLargeEncryptedSnapshots() {
        ServerContainer container = (ServerContainer) servletContext.getAttribute(ServerContainer.class.getName());

        assertNotNull(container);
        assertEquals(256 * 1024, container.getDefaultMaxTextMessageBufferSize());
    }
}
