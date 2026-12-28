package com.tickforge.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration
public class WebMvcConfig implements WebMvcConfigurer {

    private final String allowedHosts;

    public WebMvcConfig(
            @Value("${tickforge.security.allowed-hosts:localhost,127.0.0.1,::1,[::1]}") String allowedHosts) {
        this.allowedHosts = allowedHosts;
    }

    @Override
    public void addCorsMappings(CorsRegistry registry) {
        registry.addMapping("/api/**")
                .allowedOriginPatterns(SecurityGuardFilter.allowedOriginPatterns(allowedHosts))
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .maxAge(3600);
    }
}
