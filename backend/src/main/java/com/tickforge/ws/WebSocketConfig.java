package com.tickforge.ws;

import com.tickforge.config.SecurityGuardFilter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final MarketWebSocketHandler handler;
    private final String allowedHosts;

    public WebSocketConfig(MarketWebSocketHandler handler,
                          @Value("${tickforge.security.allowed-hosts:localhost,127.0.0.1,::1,[::1]}") String allowedHosts) {
        this.handler = handler;
        this.allowedHosts = allowedHosts;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(handler, "/ws/market")
                .setAllowedOriginPatterns(SecurityGuardFilter.allowedOriginPatterns(allowedHosts));
    }
}
