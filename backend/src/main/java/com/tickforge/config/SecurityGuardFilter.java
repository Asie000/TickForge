package com.tickforge.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 本地服务安全护栏：
 * 1. Host 白名单：拦截 DNS Rebinding（恶意网页把域名解析到 127.0.0.1 后用 evil.com 作为 Host 访问本地接口）；
 * 2. Origin 校验：拦截跨站网页发起的 POST/DELETE 修改本机模拟账户；
 * 3. 可选 API Token：配置 tickforge.security.api-token 后，所有 /api/** 与 WS 握手必须携带有效令牌。
 *    令牌只接受请求头（X-TickForge-Token / Authorization: Bearer）或 WS 子协议（tf-token.&lt;base64url&gt;），
 *    不接受 ?token= 查询参数，避免令牌泄漏进访问日志、浏览器历史与 Referer。
 */
@Component
@Order(1)
public class SecurityGuardFilter extends OncePerRequestFilter {

    public static final String TOKEN_HEADER = "X-TickForge-Token";
    public static final String WS_TOKEN_SUBPROTOCOL_PREFIX = "tf-token.";

    private final Set<String> allowedHosts;
    private final String apiToken;
    private final byte[] apiTokenBytes;

    public SecurityGuardFilter(
            @Value("${tickforge.security.allowed-hosts:localhost,127.0.0.1,::1,[::1]}") String allowedHosts,
            @Value("${tickforge.security.api-token:}") String apiToken
    ) {
        this.allowedHosts = Arrays.stream(allowedHosts.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        this.apiToken = apiToken == null ? "" : apiToken.trim();
        this.apiTokenBytes = this.apiToken.getBytes(StandardCharsets.UTF_8);
    }

    /**
     * 将 allowed-hosts 配置统一转换为 Spring CORS / WebSocket OriginPatterns，避免三处白名单口径不一致。
     */
    public static String[] allowedOriginPatterns(String allowedHostsConfig) {
        String raw = allowedHostsConfig == null || allowedHostsConfig.isBlank()
                ? "localhost,127.0.0.1,::1,[::1]" : allowedHostsConfig;
        Set<String> hosts = Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (hosts.contains("*")) {
            return new String[]{"*"};
        }
        List<String> patterns = new ArrayList<>();
        for (String h : hosts) {
            String bare = h.replace("[", "").replace("]", "");
            String hostForUrl = bare.contains(":") ? "[" + bare + "]" : bare;
            patterns.add("http://" + hostForUrl + ":*");
            patterns.add("https://" + hostForUrl + ":*");
        }
        if (patterns.isEmpty()) {
            return new String[]{"http://localhost:*", "http://127.0.0.1:*"};
        }
        return patterns.toArray(new String[0]);
    }

    public boolean isAllowedHostHeader(String hostHeader) {
        if (allowedHosts.contains("*")) return true;
        if (hostHeader == null || hostHeader.isBlank()) return false;
        String h = hostHeader.trim().toLowerCase(java.util.Locale.ROOT);
        if (h.startsWith("[")) {
            int end = h.indexOf(']');
            if (end > 0) h = h.substring(0, end + 1);
        } else if (h.contains(":")) {
            h = h.substring(0, h.indexOf(':'));
        }
        return allowedHosts.contains(h) || allowedHosts.contains(h.replace("[", "").replace("]", ""));
    }

    public boolean isAllowedOrigin(String originHeader) {
        if (originHeader == null || originHeader.isBlank()) return true;
        if (allowedHosts.contains("*")) return true;
        try {
            URI uri = URI.create(originHeader);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https") && !scheme.equals("ws") && !scheme.equals("wss")) {
                return false; // 拦截 null origin / sandboxed iframe / 非 http(s) 源
            }
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(java.util.Locale.ROOT);
            return isAllowedHostHeader(host);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 常量时间比较令牌，避免逐字符提前返回带来的时序侧信道。
     */
    public boolean isTokenValid(String supplied) {
        if (apiToken.isEmpty()) return true;
        if (supplied == null) return false;
        return MessageDigest.isEqual(apiTokenBytes, supplied.getBytes(StandardCharsets.UTF_8));
    }

    public String extractBearerToken(String authorizationHeader) {
        if (authorizationHeader != null && authorizationHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            String value = authorizationHeader.substring(7).trim();
            return value.isEmpty() ? null : value;
        }
        return null;
    }

    /**
     * 浏览器原生 WebSocket 无法自定义请求头，前端通过 Sec-WebSocket-Protocol 子协议传递 base64url(token)。
     */
    public String extractWsToken(String secWebSocketProtocolHeader) {
        if (secWebSocketProtocolHeader == null || secWebSocketProtocolHeader.isBlank()) return null;
        for (String part : secWebSocketProtocolHeader.split(",")) {
            String p = part.trim();
            if (p.startsWith(WS_TOKEN_SUBPROTOCOL_PREFIX)) {
                String encoded = p.substring(WS_TOKEN_SUBPROTOCOL_PREFIX.length());
                if (encoded.isEmpty()) return null;
                try {
                    byte[] decoded = Base64.getUrlDecoder().decode(encoded);
                    return new String(decoded, StandardCharsets.UTF_8);
                } catch (IllegalArgumentException e) {
                    return null;
                }
            }
        }
        return null;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // 只保护 API 与 WS；静态前端页面本身不含敏感数据，且可能被任意 Host 访问静态文件
        String uri = request.getRequestURI();
        return !(uri.startsWith("/api/") || uri.startsWith("/ws/"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!isAllowedHostHeader(request.getHeader("Host"))) {
            writeError(response, HttpServletResponse.SC_FORBIDDEN, "Host 不在允许列表内（请通过 localhost/127.0.0.1 或配置允许的主机访问）");
            return;
        }
        if (!isAllowedOrigin(request.getHeader("Origin"))) {
            writeError(response, HttpServletResponse.SC_FORBIDDEN, "跨站来源 Origin 被拒绝");
            return;
        }
        // CORS 预检 OPTIONS 浏览器不会携带自定义 Token 请求头；预检已校验过 Host/Origin 白名单，
        // 放行给 Spring CORS 处理器返回 Allow-Origin/Allow-Headers，真正的业务请求仍强制校验 Token
        boolean corsPreflight = org.springframework.web.cors.CorsUtils.isPreFlightRequest(request);
        if (apiTokenBytes.length > 0 && !corsPreflight) {
            String supplied = request.getHeader(TOKEN_HEADER);
            if (supplied == null || supplied.isBlank()) {
                supplied = extractBearerToken(request.getHeader("Authorization"));
            }
            if (supplied == null || supplied.isBlank()) {
                supplied = extractWsToken(request.getHeader("Sec-WebSocket-Protocol"));
            }
            if (!isTokenValid(supplied)) {
                writeError(response, HttpServletResponse.SC_UNAUTHORIZED, "缺少或无效的 API Token");
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private void writeError(HttpServletResponse response, int status, String msg) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"success\":false,\"status\":" + status + ",\"message\":\""
                + msg.replace("\"", "'") + "\"}");
    }
}
