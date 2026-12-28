package com.tickforge.controller;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.PriceScale;
import com.tickforge.market.InstrumentCatalog;
import com.tickforge.market.QuoteHub;
import com.tickforge.market.bar.RealTimeBarAggregator;
import com.tickforge.market.feed.MarketGateway;
import com.tickforge.persistence.TradingRuntimeService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/market")
public class MarketController {

    public record InstrumentDto(
            String symbol, String name, String market, String currency,
            long lotSize, BigDecimal tickSize, int tPlus, boolean inWatchlist, String liquidityMode
    ) {
    }

    private final InstrumentCatalog catalog;
    private final QuoteHub quoteHub;
    private final MarketGateway gateway;
    private final TradingRuntimeService runtime;
    private final Map<com.tickforge.domain.Market, com.tickforge.market.rule.MarketRule> rules = new java.util.HashMap<>();

    public MarketController(InstrumentCatalog catalog, QuoteHub quoteHub,
                            MarketGateway gateway, TradingRuntimeService runtime,
                            List<com.tickforge.market.rule.MarketRule> marketRules) {
        this.catalog = catalog;
        this.quoteHub = quoteHub;
        this.gateway = gateway;
        this.runtime = runtime;
        for (com.tickforge.market.rule.MarketRule r : marketRules) {
            rules.put(r.market(), r);
        }
    }

    @GetMapping("/instruments")
    public List<InstrumentDto> instruments() {
        List<InstrumentDto> out = new ArrayList<>();
        for (Instrument ins : catalog.all()) {
            out.add(toDto(ins));
        }
        return out;
    }

    @PostMapping("/instruments")
    public InstrumentDto addInstrument(@RequestBody Map<String, Object> body) {
        Object rawSymbol = body == null ? null : body.get("symbol");
        String symbol = rawSymbol instanceof String s ? s.trim().toUpperCase(java.util.Locale.ROOT) : "";
        if (symbol.isEmpty() || !symbol.contains(".")) {
            throw new IllegalArgumentException("symbol 需使用统一编码，如 600519.SH / 00700.HK / AAPL.US");
        }
        Instrument ins = runtime.ensureInstrumentRegistered(symbol);
        if (body.get("name") != null && !String.valueOf(body.get("name")).isBlank()) {
            runtime.registerInstrumentWithName(ins, String.valueOf(body.get("name")));
        }
        return toDto(ins);
    }

    @PostMapping("/watchlist")
    public Map<String, Object> updateWatchlist(@RequestBody Map<String, Object> body) {
        Object rawSymbol = body == null ? null : body.get("symbol");
        if (!(rawSymbol instanceof String s) || s.isBlank()) {
            throw new IllegalArgumentException("symbol 不能为空");
        }
        String symbol = s.trim().toUpperCase(java.util.Locale.ROOT);
        if (!symbol.contains(".") || "NULL".equals(symbol)) {
            throw new IllegalArgumentException("symbol 需使用统一编码，如 600519.SH / 00700.HK / AAPL.US");
        }
        Object rawFlag = body.get("inWatchlist");
        boolean flag = rawFlag == null || Boolean.parseBoolean(String.valueOf(rawFlag));
        runtime.updateWatchlist(symbol, flag);
        return Map.of("symbol", symbol, "inWatchlist", flag);
    }

    @GetMapping("/quotes")
    public List<QuoteHub.QuoteView> quotes() {
        List<QuoteHub.QuoteView> list = new ArrayList<>();
        for (Instrument ins : catalog.all()) {
            QuoteHub.QuoteView q = quoteHub.getQuote(ins.symbol());
            if (q != null) {
                list.add(q);
            }
        }
        return list;
    }

    @GetMapping("/quotes/{symbol}")
    public QuoteHub.QuoteView quote(@PathVariable String symbol) {
        QuoteHub.QuoteView q = quoteHub.getQuote(symbol.toUpperCase(java.util.Locale.ROOT));
        if (q == null) {
            throw new IllegalArgumentException("暂无该标的行情：" + symbol);
        }
        return q;
    }

    @GetMapping("/{symbol}/bars")
    public List<Map<String, Object>> bars(
            @PathVariable String symbol,
            @RequestParam(defaultValue = "1d") String interval,
            @RequestParam(defaultValue = "200") int limit) {
        String sym = symbol.toUpperCase(java.util.Locale.ROOT);
        String iv = switch (interval) {
            case "1m", "5m", "1d" -> interval;
            default -> throw new IllegalArgumentException("interval 仅支持 1m / 5m / 1d");
        };
        int safeLimit = Math.max(1, Math.min(2000, limit));
        List<Map<String, Object>> out = new ArrayList<>();
        for (RealTimeBarAggregator.BarPoint b : runtime.getBarsMerged(sym, iv, safeLimit)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("barTime", b.barTime());
            m.put("timestamp", toEpochMs(b.barTime(), iv));
            m.put("open", b.open());
            m.put("high", b.high());
            m.put("low", b.low());
            m.put("close", b.close());
            m.put("volume", b.volume());
            out.add(m);
        }
        return out;
    }

    @GetMapping("/status")
    public Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>(gateway.statusSnapshot());
        m.put("runtime", runtime.runtimeStats());
        m.put("allowManualSettle", runtime.isAllowManualSettle());
        return m;
    }

    @PostMapping("/mode")
    public Map<String, Object> switchMode(@RequestBody Map<String, String> body) {
        String rawMode = body == null ? null : body.get("mode");
        if (rawMode == null || rawMode.isBlank()) {
            throw new IllegalArgumentException("mode 不能为空，仅支持 MOCK / LIVE");
        }
        String modeStr = rawMode.trim().toUpperCase(java.util.Locale.ROOT);
        MarketGateway.FeedMode mode = switch (modeStr) {
            case "MOCK" -> MarketGateway.FeedMode.MOCK;
            case "LIVE" -> MarketGateway.FeedMode.LIVE;
            default -> throw new IllegalArgumentException("mode 仅支持 MOCK / LIVE");
        };
        gateway.setMode(mode);
        return gateway.statusSnapshot();
    }

    private InstrumentDto toDto(Instrument ins) {
        long lastFixed = quoteHub.lastPriceFixed(ins.symbol());
        long refFixed = lastFixed > 0 ? lastFixed : 10_000L;
        var rule = rules.get(ins.market());
        BigDecimal tick = rule != null
                ? PriceScale.toBigDecimal(rule.tickSizeFixed(refFixed)).stripTrailingZeros()
                : new BigDecimal("0.01");
        return new InstrumentDto(ins.symbol(), ins.name(), ins.market().name(), ins.currency(), ins.lotSize(),
                tick, ins.tPlus(), catalog.isInWatchlist(ins.symbol()), catalog.liquidityMode(ins.symbol()));
    }

    private long toEpochMs(String barTime, String interval) {
        try {
            if ("1d".equals(interval) || barTime.length() == 10) {
                return LocalDateTime.parse(barTime.substring(0, 10) + "T00:00:00")
                        .atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
            }
            String normalized = barTime.length() == 16 ? barTime + ":00" : barTime;
            return LocalDateTime.parse(normalized, DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                    .atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        } catch (Exception e) {
            return System.currentTimeMillis();
        }
    }
}
