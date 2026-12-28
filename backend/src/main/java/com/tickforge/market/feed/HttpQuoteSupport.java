package com.tickforge.market.feed;

import com.tickforge.domain.Market;
import com.tickforge.domain.PriceScale;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.Charset;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

public final class HttpQuoteSupport {

    public static final Charset GBK = Charset.forName("GBK");
    public static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 TickForge/0.2";
    /** 单次外部行情响应体硬上限：4 MiB（2400 根日 K JSON 约数百 KB，足够余量） */
    public static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    private HttpQuoteSupport() {
    }

    public static HttpClient newHttpClient() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3))
                // 禁止自动跟随重定向，避免外部源跳转至内网/元数据地址造成 SSRF 或拉大体积异常响应
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public static String getString(HttpClient client, String url, Charset charset, String referer) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(4))
                .header("User-Agent", USER_AGENT)
                .GET();
        if (referer != null) {
            builder.header("Referer", referer);
        }
        HttpResponse<InputStream> resp = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream body = resp.body()) {
            int status = resp.statusCode();
            if (status != 200) {
                throw new IllegalStateException("HTTP " + status + " from " + url
                        + (status >= 300 && status < 400 ? "（已拒绝自动重定向）" : ""));
            }
            var contentLength = resp.headers().firstValueAsLong("Content-Length");
            if (contentLength.isPresent() && contentLength.getAsLong() > MAX_RESPONSE_BYTES) {
                throw new IllegalStateException("行情响应体超过上限 " + MAX_RESPONSE_BYTES + " 字节: " + url);
            }
            byte[] bytes = body.readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES) {
                throw new IOException("行情响应体超过上限 " + MAX_RESPONSE_BYTES + " 字节: " + url);
            }
            return new String(bytes, charset);
        }
    }

    public static long fixed(String text) {
        if (text == null || text.isBlank() || text.equals("-")) {
            return 0L;
        }
        return PriceScale.toFixed(new BigDecimal(text.trim()));
    }

    public static long longOrZero(String text) {
        if (text == null || text.isBlank() || text.equals("-")) {
            return 0L;
        }
        return new BigDecimal(text.trim()).setScale(0, java.math.RoundingMode.DOWN).longValue();
    }

    /**
     * 外部 A 股/ETF 盘口成交量单位是手（部分源是股，由 adapter 显式指定），统一折算成股/份
     */
    public static List<QuoteLevel> levels(String[] parts, int startIdx, boolean inLots) {
        List<QuoteLevel> list = new ArrayList<>(5);
        for (int i = 0; i < 5; i++) {
            int pIdx = startIdx + i * 2;
            int vIdx = pIdx + 1;
            if (vIdx >= parts.length) {
                break;
            }
            long p = fixed(parts[pIdx]);
            long q = longOrZero(parts[vIdx]) * (inLots ? 100L : 1L);
            if (p > 0) {
                list.add(new QuoteLevel(p, q));
            }
        }
        return list;
    }

    public static boolean isCnVolumeInLots(Market market) {
        return market == Market.CN_A || market == Market.CN_ETF;
    }
}
