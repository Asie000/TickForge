package com.tickforge.market.feed;

import com.tickforge.domain.Instrument;
import com.tickforge.market.SymbolMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.http.HttpClient;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 腾讯行情主源：单次批量最多 50 个标的，覆盖 A/ETF/HK/US，自带 A 股五档与港美买一卖一。
 * 返回 GBK 编码文本：v_sh600519="1~名称~代码~现价~昨收~今开~...~买一价~买一量(手)~...~卖五量~...~时间戳~涨跌~涨幅~最高~最低~..."
 */
@Component
public class TencentQuoteAdapter implements MarketFeedAdapter {

    private final HttpClient client = HttpQuoteSupport.newHttpClient();

    @Override
    public String name() {
        return "TENCENT";
    }

    @Override
    public List<MarketTick> fetch(List<Instrument> instruments) throws Exception {
        List<MarketTick> result = new ArrayList<>();
        // 分批 50 个，避免 URL 过长或单批过大被截断
        for (int from = 0; from < instruments.size(); from += 50) {
            List<Instrument> batch = instruments.subList(from, Math.min(from + 50, instruments.size()));
            Map<String, Instrument> byTencentCode = new LinkedHashMap<>();
            StringBuilder codes = new StringBuilder();
            for (Instrument ins : batch) {
                String tc = SymbolMapper.toTencentCode(ins.symbol());
                byTencentCode.put(tc, ins);
                if (!codes.isEmpty()) {
                    codes.append(',');
                }
                codes.append(tc);
            }
            String body = HttpQuoteSupport.getString(client, "https://qt.gtimg.cn/q=" + codes, HttpQuoteSupport.GBK, null);
            result.addAll(parse(body, batch));
        }
        return result;
    }

    public List<MarketTick> parse(String body, List<Instrument> instruments) {
        Map<String, Instrument> byTencentCode = new LinkedHashMap<>();
        for (Instrument ins : instruments) {
            byTencentCode.put(SymbolMapper.toTencentCode(ins.symbol()), ins);
        }
        List<MarketTick> result = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (String line : body.split(";")) {
            String trimmed = line.trim();
            int eq = trimmed.indexOf("=\"");
            if (eq < 2 || !trimmed.startsWith("v_")) {
                continue;
            }
            String key = trimmed.substring(2, eq);
            Instrument ins = byTencentCode.get(key);
            if (ins == null) {
                continue;
            }
            String payload = trimmed.substring(eq + 2).replace("\"", "");
            String[] p = payload.split("~", -1);
            if (p.length < 35 || p[3].isBlank()) {
                continue;
            }
            long last = HttpQuoteSupport.fixed(p[3]);
            if (last <= 0) {
                continue;
            }
            boolean cnLots = HttpQuoteSupport.isCnVolumeInLots(ins.market());
            long vol = HttpQuoteSupport.longOrZero(p[6]) * (cnLots ? 100L : 1L);
            BigDecimal turnover = parseTurnover(p);
            result.add(new MarketTick(
                    ins.symbol(),
                    p[1].isBlank() ? ins.name() : p[1],
                    ins.market(),
                    last,
                    HttpQuoteSupport.fixed(p[4]),
                    HttpQuoteSupport.fixed(p[5]),
                    HttpQuoteSupport.fixed(p[33]),
                    HttpQuoteSupport.fixed(p[34]),
                    vol,
                    turnover,
                    HttpQuoteSupport.levels(p, 9, cnLots),
                    HttpQuoteSupport.levels(p, 19, cnLots),
                    name(),
                    now,
                    false
            ));
        }
        return result;
    }

    private BigDecimal parseTurnover(String[] p) {
        try {
            if (p.length > 35 && p[35].contains("/")) {
                String[] parts = p[35].split("/");
                if (parts.length >= 3) {
                    return new BigDecimal(parts[2]);
                }
            }
        } catch (Exception ignored) {
        }
        return BigDecimal.ZERO;
    }
}
