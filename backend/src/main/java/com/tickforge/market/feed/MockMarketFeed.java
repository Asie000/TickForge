package com.tickforge.market.feed;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.PriceScale;
import com.tickforge.market.rule.MarketRule;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 离线 Mock 行情源：围绕锚定价做均值回归随机游走，生成 5 档买卖盘。
 * 非交易时段（晚上/周末）也能完整驱动盘口、K 线聚合、虚拟做市与撮合成交。
 */
@Component
public class MockMarketFeed {

    private static final Map<String, String> DEFAULT_ANCHORS = Map.of(
            "600519.SH", "1531.49",
            "300750.SZ", "206.40",
            "510300.SH", "3.978",
            "00700.HK", "359.00",
            "09988.HK", "150.00",
            "AAPL.US", "345.67",
            "NVDA.US", "190.00",
            "BABA.US", "85.29"
    );

    private final Map<com.tickforge.domain.Market, MarketRule> rules = new ConcurrentHashMap<>();
    private final Map<String, MockState> states = new ConcurrentHashMap<>();
    private final Random random = new Random();

    public MockMarketFeed(List<MarketRule> ruleList) {
        for (MarketRule r : ruleList) {
            rules.put(r.market(), r);
        }
    }

    private static final class MockState {
        long anchorFixed;
        long lastFixed;
        long cumVolume;

        MockState(long anchorFixed) {
            this.anchorFixed = anchorFixed;
            this.lastFixed = anchorFixed;
        }
    }

    /**
     * 若外部真实行情已拉到过价格，用真实价做 Mock 锚点，切换 Mock 时价格不跳变
     */
    public void anchorFromExternal(String symbol, long priceFixed) {
        if (priceFixed <= 0) {
            return;
        }
        MockState st = states.computeIfAbsent(symbol, k -> new MockState(priceFixed));
        st.anchorFixed = priceFixed;
        st.lastFixed = priceFixed;
    }

    public MarketTick nextTick(Instrument ins) {
        MockState st = states.computeIfAbsent(ins.symbol(), k -> {
            String preset = DEFAULT_ANCHORS.get(k);
            long anchor = preset != null ? PriceScale.toFixed(new BigDecimal(preset)) : PriceScale.toFixed(new BigDecimal("10.00"));
            return new MockState(anchor);
        });
        MarketRule rule = rules.get(ins.market());
        long tick = rule != null ? rule.tickSizeFixed(st.lastFixed) : 100L;

        // 均值回归 + 小幅随机冲击（约 -0.6% ~ +0.6% 相对锚点，单步最多跳 3~8 个 tick）
        double pull = (st.anchorFixed - st.lastFixed) / (double) st.anchorFixed * 0.08;
        double shock = (random.nextGaussian() * 0.0018) + pull;
        long deltaTicks = Math.round(shock * st.lastFixed / Math.max(1L, tick));
        deltaTicks = Math.max(-8L, Math.min(8L, deltaTicks));
        long newPrice = Math.max(tick * 10L, st.lastFixed + deltaTicks * tick);
        newPrice = alignToTick(newPrice, tick);
        long step = Math.abs(newPrice - st.lastFixed) / tick;
        st.lastFixed = newPrice;

        // 控制单 tick 成交手数，使 5m 合成量能与真实 A 股分钟级量级接近，避免量能柱把历史柱压成零头
        long volDelta = Math.max(1L, (long) (ins.lotSize() * (1 + random.nextInt(4)) * (1 + step * 0.25)));
        st.cumVolume += volDelta;

        long halfSpread = tick;
        List<QuoteLevel> bids = new ArrayList<>(5);
        List<QuoteLevel> asks = new ArrayList<>(5);
        long prevClose = st.anchorFixed;
        long bestBid = alignToTick(newPrice - halfSpread, tick);
        long bestAsk = alignToTick(newPrice + halfSpread, tick);
        for (int i = 0; i < 5; i++) {
            long bp = bestBid - i * tick;
            long ap = bestAsk + i * tick;
            if (bp > 0) {
                bids.add(new QuoteLevel(bp, ins.lotSize() * (50 + random.nextInt(400))));
            }
            asks.add(new QuoteLevel(ap, ins.lotSize() * (50 + random.nextInt(400))));
        }

        long open = prevClose;
        long high = Math.max(newPrice, prevClose) + tick * random.nextInt(5);
        long low = Math.min(newPrice, prevClose) - tick * random.nextInt(5);
        BigDecimal turnover = PriceScale.calcAmount(newPrice, st.cumVolume);
        return new MarketTick(
                ins.symbol(),
                ins.name(),
                ins.market(),
                newPrice,
                prevClose,
                open,
                high,
                low,
                st.cumVolume,
                turnover,
                bids,
                asks,
                "MOCK",
                System.currentTimeMillis(),
                false
        );
    }

    public List<MarketTick> nextTicks(List<Instrument> instruments) {
        List<MarketTick> list = new ArrayList<>(instruments.size());
        for (Instrument ins : instruments) {
            list.add(nextTick(ins));
        }
        return list;
    }

    private long alignToTick(long price, long tick) {
        return Math.round(price / (double) tick) * tick;
    }

    public Map<String, BigDecimal> currentPrices() {
        Map<String, BigDecimal> out = new HashMap<>();
        states.forEach((k, v) -> out.put(k, BigDecimal.valueOf(v.lastFixed, 4)));
        return out;
    }
}
