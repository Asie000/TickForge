package com.tickforge.market.feed;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tickforge.domain.Instrument;
import com.tickforge.market.SymbolMapper;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 东方财富 L1 快照备源：A/ETF/HK/US 全覆盖；免费接口不带五档盘口时返回空盘口，由虚拟做市机器人按最新价铺设深度。
 */
@Component
public class EastMoneyQuoteAdapter implements MarketFeedAdapter {

    private final HttpClient client = HttpQuoteSupport.newHttpClient();
    private final ObjectMapper objectMapper;

    public EastMoneyQuoteAdapter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    public String name() {
        return "EASTMONEY";
    }

    @Override
    public List<MarketTick> fetch(List<Instrument> instruments) throws Exception {
        if (instruments.isEmpty()) {
            return List.of();
        }
        StringBuilder secids = new StringBuilder();
        for (Instrument ins : instruments) {
            for (String secid : SymbolMapper.toEastMoneySecids(ins.symbol())) {
                if (!secids.isEmpty()) {
                    secids.append(',');
                }
                secids.append(secid);
            }
        }
        String fields = "f12,f13,f14,f2,f3,f5,f6,f15,f16,f17,f18";
        String url = "https://push2.eastmoney.com/api/qt/ulist.np/get?fltt=2&invt=2&secids="
                + URLEncoder.encode(secids.toString(), StandardCharsets.UTF_8) + "&fields=" + fields;
        String json = HttpQuoteSupport.getString(client, url, StandardCharsets.UTF_8, null);
        return parse(json, instruments);
    }

    public List<MarketTick> parse(String json, List<Instrument> instruments) throws Exception {
        Map<String, Instrument> byCode = new HashMap<>();
        for (Instrument ins : instruments) {
            byCode.putIfAbsent(SymbolMapper.codeOf(ins.symbol()), ins);
        }
        JsonNode root = objectMapper.readTree(json);
        JsonNode diff = root.path("data").path("diff");
        List<MarketTick> result = new ArrayList<>();
        long now = System.currentTimeMillis();
        if (!diff.isArray()) {
            return result;
        }
        for (JsonNode node : diff) {
            String code = node.path("f12").asText("");
            Instrument ins = byCode.get(code);
            if (ins == null) {
                continue;
            }
            JsonNode f2 = node.get("f2");
            if (f2 == null || f2.isNull() || !f2.isNumber()) {
                continue;
            }
            long last = HttpQuoteSupport.fixed(f2.asText());
            if (last <= 0) {
                continue;
            }
            boolean cnLots = HttpQuoteSupport.isCnVolumeInLots(ins.market());
            long vol = node.path("f5").asLong(0L) * (cnLots ? 100L : 1L);
            result.add(new MarketTick(
                    ins.symbol(),
                    node.path("f14").asText(ins.name()),
                    ins.market(),
                    last,
                    HttpQuoteSupport.fixed(node.path("f18").asText("0")),
                    HttpQuoteSupport.fixed(node.path("f17").asText("0")),
                    HttpQuoteSupport.fixed(node.path("f15").asText("0")),
                    HttpQuoteSupport.fixed(node.path("f16").asText("0")),
                    vol,
                    node.path("f6").isNumber() ? BigDecimal.valueOf(node.path("f6").asDouble()) : BigDecimal.ZERO,
                    List.of(),
                    List.of(),
                    name(),
                    now,
                    false
            ));
        }
        return result;
    }
}
