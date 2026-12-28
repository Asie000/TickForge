package com.tickforge.market.feed;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.market.SymbolMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 新浪备源：主要兜底 A 股与 ETF（自带 A 股五档，成交量单位已是股）。港美股格式差异大，交给腾讯/东财。
 */
@Component
public class SinaQuoteAdapter implements MarketFeedAdapter {

    private final HttpClient client = HttpQuoteSupport.newHttpClient();

    @Override
    public String name() {
        return "SINA";
    }

    @Override
    public List<MarketTick> fetch(List<Instrument> instruments) throws Exception {
        List<Instrument> supported = instruments.stream()
                .filter(i -> i.market() == Market.CN_A || i.market() == Market.CN_ETF)
                .toList();
        if (supported.isEmpty()) {
            return List.of();
        }
        StringBuilder codes = new StringBuilder();
        for (Instrument ins : supported) {
            String tc = SymbolMapper.toTencentCode(ins.symbol()); // sh/sz/bj 前缀与新浪一致
            if (!codes.isEmpty()) {
                codes.append(',');
            }
            codes.append(tc);
        }
        String body = HttpQuoteSupport.getString(client,
                "https://hq.sinajs.cn/list=" + codes, HttpQuoteSupport.GBK,
                "https://finance.sina.com.cn");
        return parse(body, supported);
    }

    public List<MarketTick> parse(String body, List<Instrument> instruments) {
        Map<String, Instrument> bySinaCode = new HashMap<>();
        for (Instrument ins : instruments) {
            if (ins.market() == Market.CN_A || ins.market() == Market.CN_ETF) {
                bySinaCode.put(SymbolMapper.toTencentCode(ins.symbol()), ins);
            }
        }
        List<MarketTick> result = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (String line : body.split(";")) {
            String trimmed = line.trim();
            int eq = trimmed.indexOf("=\"");
            if (eq < 0 || !trimmed.startsWith("var hq_str_")) {
                continue;
            }
            String prefix = "var hq_str_";
            int start = prefix.length();
            String key = trimmed.substring(start, eq);
            Instrument ins = bySinaCode.get(key);
            if (ins == null) {
                continue;
            }
            String payload = line.substring(eq + 2).replace("\"", "");
            String[] p = payload.split(",", -1);
            if (p.length < 32 || p[3].isBlank()) {
                continue;
            }
            long last = HttpQuoteSupport.fixed(p[3]);
            if (last <= 0) {
                continue;
            }
            // 新浪：10..19 买盘(量,价)，20..29 卖盘(量,价) —— 转成统一 levels 结构
            List<QuoteLevel> bids = new ArrayList<>();
            List<QuoteLevel> asks = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                long bq = HttpQuoteSupport.longOrZero(p[10 + i * 2]);
                long bp = HttpQuoteSupport.fixed(p[11 + i * 2]);
                if (bp > 0) {
                    bids.add(new QuoteLevel(bp, bq));
                }
                long aq = HttpQuoteSupport.longOrZero(p[20 + i * 2]);
                long ap = HttpQuoteSupport.fixed(p[21 + i * 2]);
                if (ap > 0) {
                    asks.add(new QuoteLevel(ap, aq));
                }
            }
            result.add(new MarketTick(
                    ins.symbol(),
                    p[0].isBlank() ? ins.name() : p[0],
                    ins.market(),
                    last,
                    HttpQuoteSupport.fixed(p[2]),
                    HttpQuoteSupport.fixed(p[1]),
                    HttpQuoteSupport.fixed(p[4]),
                    HttpQuoteSupport.fixed(p[5]),
                    HttpQuoteSupport.longOrZero(p[8]),
                    new BigDecimal(p[9].isBlank() ? "0" : p[9]),
                    bids,
                    asks,
                    name(),
                    now,
                    false
            ));
        }
        return result;
    }
}
