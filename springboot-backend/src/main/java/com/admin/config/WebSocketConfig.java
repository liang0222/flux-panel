package com.admin.config;

import com.admin.common.utils.WebSocketServer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.standard.ServletServerContainerFactoryBean;


@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    static final int MAX_TEXT_MESSAGE_BUFFER_BYTES = 256 * 1024;

    private final WebSocketInterceptor webSocketInterceptor;
    private final PanelOriginPolicy originPolicy;

    public WebSocketConfig(WebSocketInterceptor webSocketInterceptor, PanelOriginPolicy originPolicy) {
        this.webSocketInterceptor = webSocketInterceptor;
        this.originPolicy = originPolicy;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry webSocketHandlerRegistry) {
        webSocketHandlerRegistry
                .addHandler(myHandler(), "/system-info")
                .setAllowedOrigins(originPolicy.allowedOrigins().toArray(String[]::new))
                .addInterceptors(webSocketInterceptor);
    }


    @Bean
    public WebSocketHandler myHandler() {
        return new WebSocketServer();
    }

    @Bean
    @ConditionalOnProperty(prefix = "flux.websocket", name = "large-message-support-enabled", havingValue = "true")
    public ServletServerContainerFactoryBean webSocketContainerFactory() {
        ServletServerContainerFactoryBean container = new ServletServerContainerFactoryBean();
        // Encrypted GetActiveServices snapshots exceed Tomcat's small default once a node
        // has many listeners. Keep the limit bounded while allowing normal large snapshots.
        container.setMaxTextMessageBufferSize(MAX_TEXT_MESSAGE_BUFFER_BYTES);
        return container;
    }

}
