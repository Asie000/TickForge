package com.tickforge.market.bar;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.market.SymbolMapper;
import com.tickforge.market.feed.HttpQuoteSupport;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 历史 K 线预灌：腾讯 ifzq.gtimg.cn 为主（实测低延迟稳定），东财 push2his 为备。
 * 网络抓取在后台线程执行，落库由调用方投递到异步持久化单写线程。
 */
@Service
public class KlineHistoryService {

    private final ObjectMapper objectMapper;
    private final RealTimeBarAggregator barAggregator;
    private final HttpClient client = HttpQuoteSupport.newHttpClient();
    private final Map<String, String> resolvedUsCodeCache = new ConcurrentHashMap<>();

    public KlineHistoryService(ObjectMapper objectMapper, RealTimeBarAggregator barAggregator) {
        this.objectMapper = objectMapper;
        this.barAggregator = barAggregator;
    }

    /**
     * 回测专用纯拉取：支持起止日期（yyyy-MM-dd），不写入实时 K 线聚合器，不触碰模拟盘图表缓存。
     */
    public List<RealTimeBarAggregator.BarPoint> fetchForBacktest(Instrument ins, String interval, String startDate, String endDate, int limit) {
        if ("1d".equals(interval)) {
            for (String code : tencentDayCodeCandidates(ins)) {
                try {
                    // 腾讯单次上限约 800 根，长区间按 3 年分段拉取合并去重，避免静默截断
                    List<RealTimeBarAggregator.BarPoint> list = fetchDailyInSegments(ins, code, startDate, endDate, limit);
                    list = filterByDateRange(list, startDate, endDate);
                    if (list.size() >= 2) return list;
                } catch (Exception ignored) {
                }
            }
            List<RealTimeBarAggregator.BarPoint> em = fetchFromEastMoneyFallback(ins, "1d", limit);
            return filterByDateRange(em, startDate, endDate);
        }
        try {
            if (ins.market() == Market.CN_A || ins.market() == Market.CN_ETF) {
                String paramCode = SymbolMapper.toTencentCode(ins.symbol());
                String span = "1m".equals(interval) ? "m1" : "m5";
                String url = "https://ifzq.gtimg.cn/appstock/app/kline/mkline?param=" + paramCode + "," + span + ",," + Math.min(800, limit);
                String json = HttpQuoteSupport.getString(client, url, StandardCharsets.UTF_8, null);
                return filterByDateRange(parseTencentMinute(ins, interval, json), startDate, endDate);
            }
        } catch (Exception ignored) {
        }
        return List.of();
    }

    public static List<RealTimeBarAggregator.BarPoint> filterByDateRange(
            List<RealTimeBarAggregator.BarPoint> list, String startDate, String endDate) {
        String s = startDate == null || startDate.isBlank() ? null : startDate.substring(0, 10);
        String e = endDate == null || endDate.isBlank() ? null : endDate.substring(0, 10);
        return list.stream()
                .filter(b -> s == null || b.barTime().substring(0, 10).compareTo(s) >= 0)
                .filter(b -> e == null || b.barTime().substring(0, 10).compareTo(e) <= 0)
                .toList();
    }

    public List<RealTimeBarAggregator.BarPoint> fetchAndMergeHistory(Instrument ins, String interval, int limit) {
        List<RealTimeBarAggregator.BarPoint> out = fetchFromTencent(ins, interval, limit);
        if (out.isEmpty()) {
            out = fetchFromEastMoneyFallback(ins, interval, limit);
        }
        if (!out.isEmpty()) {
            barAggregator.upsertHistory(ins.symbol(), interval, out);
        }
        return out;
    }

    private List<RealTimeBarAggregator.BarPoint> fetchFromTencent(Instrument ins, String interval, int limit) {
        try {
            if ("1d".equals(interval)) {
                return fetchTencentDaily(ins, limit);
            }
            if (ins.market() != Market.CN_A && ins.market() != Market.CN_ETF) {
                return List.of();
            }
            String paramCode = SymbolMapper.toTencentCode(ins.symbol());
            String span = "1m".equals(interval) ? "m1" : "m5";
            String url = "https://ifzq.gtimg.cn/appstock/app/kline/mkline?param=" + paramCode + "," + span + ",," + limit;
            String json = HttpQuoteSupport.getString(client, url, StandardCharsets.UTF_8, null);
            return parseTencentMinute(ins, interval, json);
        } catch (Exception e) {
            return List.of();
        }
    }

    public List<RealTimeBarAggregator.BarPoint> parseTencentMinute(Instrument ins, String interval, String json) throws Exception {
        String paramCode = SymbolMapper.toTencentCode(ins.symbol());
        String span = "1m".equals(interval) ? "m1" : "m5";
        JsonNode arr = objectMapper.readTree(json).path("data").path(paramCode).path(span);
        if (!arr.isArray() || arr.isEmpty()) {
            return List.of();
        }
        List<RealTimeBarAggregator.BarPoint> out = new ArrayList<>();
        for (JsonNode n : arr) {
            String rawTime = n.get(0).asText(); // 202612251455
            if (rawTime.length() < 12) continue;
            String barTime = rawTime.substring(0, 4) + "-" + rawTime.substring(4, 6) + "-" + rawTime.substring(6, 8)
                    + " " + rawTime.substring(8, 10) + ":" + rawTime.substring(10, 12) + ":00";
            BigDecimal open = new BigDecimal(n.get(1).asText());
            BigDecimal close = new BigDecimal(n.get(2).asText());
            BigDecimal high = new BigDecimal(n.get(3).asText());
            BigDecimal low = new BigDecimal(n.get(4).asText());
            long vol = new BigDecimal(n.get(5).asText()).longValue() * 100L; // 手 -> 股
            out.add(new RealTimeBarAggregator.BarPoint(ins.symbol(), interval, barTime, open, high, low, close, vol));
        }
        return out;
    }

    private List<RealTimeBarAggregator.BarPoint> fetchDailyInSegments(Instrument ins, String code,
                                                                     String startDate, String endDate, int limit)
            throws Exception {
        LocalDate end = endDate != null && !endDate.isBlank() ? LocalDate.parse(endDate.substring(0, 10)) : LocalDate.now();
        LocalDate start = startDate != null && !startDate.isBlank() ? LocalDate.parse(startDate.substring(0, 10)) : null;
        int singleCount = Math.min(800, Math.max(100, limit));
        if (start == null || java.time.temporal.ChronoUnit.DAYS.between(start, end) <= 1100) {
            String s = start != null ? start.toString() : "";
            String e = endDate != null ? endDate.substring(0, 10) : "";
            String url = "https://ifzq.gtimg.cn/appstock/app/fqkline/get?param=" + code + ",day," + s + "," + e
                    + "," + singleCount + ",qfq";
            String json = HttpQuoteSupport.getString(client, url, StandardCharsets.UTF_8, null);
            return parseTencentDaily(ins, code, json);
        }
        Map<String, RealTimeBarAggregator.BarPoint> merged = new java.util.TreeMap<>();
        LocalDate cursor = start;
        int maxSegments = 30; // 最多覆盖 90 年，防止异常死循环
        for (int seg = 0; seg < maxSegments && cursor.isBefore(end.plusDays(1)); seg++) {
            LocalDate segEnd = cursor.plusYears(3).minusDays(1);
            if (segEnd.isAfter(end)) segEnd = end;
            String url = "https://ifzq.gtimg.cn/appstock/app/fqkline/get?param=" + code + ",day,"
                    + cursor + "," + segEnd + ",800,qfq";
            String json = HttpQuoteSupport.getString(client, url, StandardCharsets.UTF_8, null);
            for (var b : parseTencentDaily(ins, code, json)) {
                merged.put(b.barTime(), b);
            }
            cursor = segEnd.plusDays(1);
        }
        return new ArrayList<>(merged.values());
    }

    private List<RealTimeBarAggregator.BarPoint> fetchTencentDaily(Instrument ins, int limit) throws Exception {
        for (String code : tencentDayCodeCandidates(ins)) {
            String url = "https://ifzq.gtimg.cn/appstock/app/fqkline/get?param=" + code + ",day,,," + limit + ",qfq";
            String json = HttpQuoteSupport.getString(client, url, StandardCharsets.UTF_8, null);
            List<RealTimeBarAggregator.BarPoint> out = parseTencentDaily(ins, code, json);
            if (out.isEmpty()) continue;
            String lastDate = out.get(out.size() - 1).barTime();
            if (out.size() < 5 || lastDate.compareTo(LocalDate.now().minusDays(45).toString()) < 0) {
                continue; // 防无后缀美股代码串到陈旧标的
            }
            if (ins.market() == Market.US) {
                resolvedUsCodeCache.put(ins.symbol(), code);
            }
            return out;
        }
        return List.of();
    }

    public List<RealTimeBarAggregator.BarPoint> parseTencentDaily(Instrument ins, String paramCode, String json) throws Exception {
        JsonNode node = objectMapper.readTree(json).path("data").path(paramCode);
        JsonNode arr = node.path("qfqday");
        if (!arr.isArray() || arr.isEmpty()) {
            arr = node.path("day");
        }
        if (!arr.isArray() || arr.isEmpty()) {
            return List.of();
        }
        List<RealTimeBarAggregator.BarPoint> out = new ArrayList<>();
        for (JsonNode n : arr) {
            String barTime = n.get(0).asText();
            BigDecimal open = new BigDecimal(n.get(1).asText());
            BigDecimal close = new BigDecimal(n.get(2).asText());
            BigDecimal high = new BigDecimal(n.get(3).asText());
            BigDecimal low = new BigDecimal(n.get(4).asText());
            long vol = new BigDecimal(n.get(5).asText()).longValue();
            if (ins.market() == Market.CN_A || ins.market() == Market.CN_ETF) {
                vol *= 100L;
            }
            out.add(new RealTimeBarAggregator.BarPoint(ins.symbol(), "1d", barTime, open, high, low, close, vol));
        }
        return out;
    }

    private List<String> tencentDayCodeCandidates(Instrument ins) {
        if (ins.market() != Market.US) {
            return List.of(SymbolMapper.toTencentCode(ins.symbol()));
        }
        String cached = resolvedUsCodeCache.get(ins.symbol());
        String code = SymbolMapper.codeOf(ins.symbol());
        if (cached != null) return List.of(cached);
        return List.of("us" + code + ".OQ", "us" + code + ".N");
    }

    private List<RealTimeBarAggregator.BarPoint> fetchFromEastMoneyFallback(Instrument ins, String interval, int limit) {
        String klt = switch (interval) {
            case "1m" -> "1";
            case "5m" -> "5";
            default -> "101";
        };
        for (String secid : SymbolMapper.toEastMoneySecids(ins.symbol())) {
            try {
                String url = "https://push2his.eastmoney.com/api/qt/stock/kline/get?secid=" + secid
                        + "&klt=" + klt + "&fqt=1&lmt=" + limit + "&end=20500101"
                        + "&fields1=f1,f2,f3&fields2=f51,f52,f53,f54,f55,f56,f57";
                String json = HttpQuoteSupport.getString(client, url, StandardCharsets.UTF_8, null);
                JsonNode klines = objectMapper.readTree(json).path("data").path("klines");
                if (!klines.isArray() || klines.isEmpty()) continue;
                List<RealTimeBarAggregator.BarPoint> out = new ArrayList<>();
                for (JsonNode n : klines) {
                    String[] p = n.asText().split(",");
                    if (p.length < 6) continue;
                    String barTime = "1d".equals(interval) ? p[0] : (p[0].length() == 16 ? p[0] + ":00" : p[0]);
                    long vol = new BigDecimal(p[5]).longValue();
                    if (ins.market() == Market.CN_A || ins.market() == Market.CN_ETF) vol *= 100L;
                    out.add(new RealTimeBarAggregator.BarPoint(ins.symbol(), interval, barTime,
                            new BigDecimal(p[1]), new BigDecimal(p[3]), new BigDecimal(p[4]), new BigDecimal(p[2]), vol));
                }
                return out;
            } catch (Exception ignored) {
            }
        }
        return List.of();
    }
}
