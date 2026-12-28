package com.tickforge.market;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 标的元数据目录（屏蔽市场/手数/T+0 差异，管理自选标记与流动性模式）
 */
@Component
public class InstrumentCatalog {

    private final Map<String, Instrument> instruments = new ConcurrentHashMap<>();
    private final Map<String, String> liquidityModes = new ConcurrentHashMap<>();
    private final Map<String, Boolean> watchlistFlags = new ConcurrentHashMap<>();

    public InstrumentCatalog() {
        // 内置演示标的（港股每手股数按标的实际设置）
        register(new Instrument("600519.SH", "贵州茅台", Market.CN_A, "CNY", 100, 4, 1), true, "HYBRID_L1");
        register(new Instrument("300750.SZ", "宁德时代", Market.CN_A, "CNY", 100, 4, 1), true, "HYBRID_L1");
        register(new Instrument("510300.SH", "沪深300ETF", Market.CN_ETF, "CNY", 100, 4, 1), true, "HYBRID_L1");
        register(new Instrument("588000.SH", "科创50ETF", Market.CN_ETF, "CNY", 100, 4, 1), false, "HYBRID_L1");
        register(new Instrument("00700.HK", "腾讯控股", Market.HK, "HKD", 100, 4, 0), true, "HYBRID_L1");
        register(new Instrument("09988.HK", "阿里巴巴-W", Market.HK, "HKD", 100, 4, 0), true, "HYBRID_L1");
        register(new Instrument("AAPL.US", "苹果", Market.US, "USD", 1, 4, 0), true, "HYBRID_L1");
        register(new Instrument("BABA.US", "阿里巴巴", Market.US, "USD", 1, 4, 0), false, "HYBRID_L1");
    }

    public void register(Instrument instrument, boolean inWatchlist, String liquidityMode) {
        instruments.put(instrument.symbol(), instrument);
        if (inWatchlist) {
            watchlistFlags.put(instrument.symbol(), true);
        } else {
            watchlistFlags.putIfAbsent(instrument.symbol(), false);
        }
        liquidityModes.put(instrument.symbol(), liquidityMode == null ? "HYBRID_L1" : liquidityMode);
    }

    public Instrument get(String symbol) {
        return instruments.get(symbol.toUpperCase(java.util.Locale.ROOT));
    }

    public List<Instrument> all() {
        return instruments.values().stream()
                .sorted((a, b) -> a.symbol().compareTo(b.symbol()))
                .toList();
    }

    public List<Instrument> watchlist() {
        List<Instrument> list = new ArrayList<>();
        for (Instrument ins : instruments.values()) {
            if (Boolean.TRUE.equals(watchlistFlags.get(ins.symbol()))) {
                list.add(ins);
            }
        }
        return list;
    }

    public Collection<String> watchlistSymbols() {
        return List.copyOf(watchlistFlags.entrySet().stream()
                .filter(Map.Entry::getValue).map(Map.Entry::getKey).toList());
    }

    public void setWatchlist(String symbol, boolean flag) {
        String s = symbol.toUpperCase(java.util.Locale.ROOT);
        if (instruments.containsKey(s)) {
            watchlistFlags.put(s, flag);
        }
    }

    public boolean isInWatchlist(String symbol) {
        return Boolean.TRUE.equals(watchlistFlags.get(symbol));
    }

    public String liquidityMode(String symbol) {
        return liquidityModes.getOrDefault(symbol, "HYBRID_L1");
    }
}
