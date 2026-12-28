package com.tickforge.market;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.PriceScale;
import com.tickforge.market.calendar.MarketCalendar;
import com.tickforge.market.feed.EastMoneyQuoteAdapter;
import com.tickforge.market.feed.MarketTick;
import com.tickforge.market.feed.MockMarketFeed;
import com.tickforge.market.feed.SinaQuoteAdapter;
import com.tickforge.market.feed.TencentQuoteAdapter;
import com.tickforge.market.rule.CnAShareRule;
import com.tickforge.market.rule.CnEtfRule;
import com.tickforge.market.rule.HkEquityRule;
import com.tickforge.market.rule.UsEquityRule;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class QuoteAdapterParsingTest {

    private static final List<Instrument> INS = List.of(
            new Instrument("600519.SH", "贵州茅台", Market.CN_A, "CNY", 100, 4, 1),
            new Instrument("00700.HK", "腾讯控股", Market.HK, "HKD", 100, 4, 0),
            new Instrument("AAPL.US", "苹果", Market.US, "USD", 1, 4, 0),
            new Instrument("BABA.US", "阿里巴巴", Market.US, "USD", 1, 4, 0)
    );

    @Test
    void tencentRealSampleParsesAllMarketsAndLotsToShares() {
        String sample = """
                v_sh600519="1~贵州茅台~600519~1531.49~1526.75~1518.75~20681~13018~7663~1531.30~1~1531.26~1~1531.14~1~1531.11~1~1531.10~1~1531.49~44~1531.50~2~1531.90~2~1531.91~2~1531.99~2~~20261225161444~4.74~0.31~1537.70~1518.00~1531.49/20681/3166580645~20681~316658~0.17~23.30";
                v_hk00700="100~腾讯控股~00700~359.000~360.600~356.800~10113183.0~0~0~359.000~0~0~0~0~0~0~0~0~0~359.000~0~0~0~0~0~0~0~0~0~10113183.0~2026/12/24 11:59:59~-1.600~-0.44~361.600~355.800~359.000~10113183.0~3621857086.630";
                v_usAAPL="200~苹果~AAPL.OQ~345.67~342.43~343.58~12929927~0~0~345.52~40~0~0~0~0~0~0~0~0~345.55~80~0~0~0~0~0~0~0~0~~2026-12-24 13:00:01~3.24~0.95~345.83~342.60~USD~12929927~4459499790";
                """;
        TencentQuoteAdapter adapter = new TencentQuoteAdapter();
        List<MarketTick> ticks = adapter.parse(sample, INS);
        assertThat(ticks).hasSize(3);

        MarketTick moutai = ticks.stream().filter(t -> t.symbol().equals("600519.SH")).findFirst().orElseThrow();
        assertThat(moutai.lastPriceFixed()).isEqualTo(PriceScale.toFixed(new BigDecimal("1531.49")));
        assertThat(moutai.cumulativeVolume()).isEqualTo(2_068_100L); // 20681 手 * 100
        assertThat(moutai.bids()).hasSize(5);
        assertThat(moutai.bids().get(0).priceFixed()).isEqualTo(PriceScale.toFixed(new BigDecimal("1531.30")));
        assertThat(moutai.bids().get(0).quantity()).isEqualTo(100L); // 1 手 -> 100 股
        assertThat(moutai.asks()).hasSize(5);
        assertThat(moutai.turnover()).isEqualByComparingTo("3166580645");

        // 美股 field[2] 是 AAPL.OQ，但按 v_usAAPL 键映射回 AAPL.US，不会串标的
        MarketTick apple = ticks.stream().filter(t -> t.symbol().equals("AAPL.US")).findFirst().orElseThrow();
        assertThat(apple.lastPrice()).isEqualByComparingTo("345.67");
        assertThat(apple.cumulativeVolume()).isEqualTo(12_929_927L);
    }

    @Test
    void eastMoneyRealSampleHandlesMixedUsExchangesAndCnLots() throws Exception {
        String json = "{\"rc\":0,\"data\":{\"total\":4,\"diff\":["
                + "{\"f2\":1531.49,\"f5\":20681,\"f6\":3166580645.0,\"f12\":\"600519\",\"f13\":1,\"f14\":\"贵州茅台\",\"f15\":1537.7,\"f16\":1518.0,\"f17\":1518.75,\"f18\":1526.75},"
                + "{\"f2\":345.67,\"f5\":12929927,\"f12\":\"AAPL\",\"f13\":105,\"f14\":\"苹果\",\"f18\":342.43},"
                + "{\"f2\":85.29,\"f5\":5000000,\"f12\":\"BABA\",\"f13\":106,\"f14\":\"阿里巴巴\",\"f18\":85.12},"
                + "{\"f2\":359.0,\"f5\":10113183,\"f12\":\"00700\",\"f13\":116,\"f14\":\"腾讯控股\",\"f18\":360.6}]}}";
        EastMoneyQuoteAdapter adapter = new EastMoneyQuoteAdapter(new ObjectMapper());
        List<MarketTick> ticks = adapter.parse(json, INS);
        assertThat(ticks).hasSize(4);
        assertThat(ticks.stream().filter(t -> t.symbol().equals("BABA.US")).findFirst().orElseThrow().lastPrice())
                .isEqualByComparingTo("85.29");
        assertThat(ticks.stream().filter(t -> t.symbol().equals("600519.SH")).findFirst().orElseThrow().cumulativeVolume())
                .isEqualTo(2_068_100L);
        assertThat(ticks.stream().filter(t -> t.symbol().equals("00700.HK")).findFirst().orElseThrow().cumulativeVolume())
                .isEqualTo(10_113_183L);
    }

    @Test
    void sinaRealSampleParsesFiveLevelsInShares() {
        String sample = "var hq_str_sh600519=\"贵州茅台,1518.750,1526.750,1531.490,1537.700,1518.000,1531.300,1531.490,"
                + "2068055,3166580645.000,100,1531.300,100,1531.260,100,1531.140,100,1531.110,100,1531.100,"
                + "4350,1531.490,200,1531.500,200,1531.900,200,1531.910,200,1531.990,2026-12-25,15:34:58,00\";";
        SinaQuoteAdapter adapter = new SinaQuoteAdapter();
        List<MarketTick> ticks = adapter.parse(sample, INS);
        assertThat(ticks).hasSize(1);
        assertThat(ticks.getFirst().bids().get(0).quantity()).isEqualTo(100L);
        assertThat(ticks.getFirst().asks().get(0).quantity()).isEqualTo(4350L);
        assertThat(ticks.getFirst().cumulativeVolume()).isEqualTo(2_068_055L);
    }

    @Test
    void marketCalendarAndMockFeedBehaveDeterministicallyInShape() {
        MarketCalendar calendar = new MarketCalendar();
        // 2026-12-27 是周日 -> A 股周末休市
        assertThat(calendar.evaluate(Market.CN_A, Instant.parse("2026-12-27T04:00:00Z")).status())
                .isEqualTo("WEEKEND_CLOSED");
        // 2026-12-28 周一 02:00 UTC = 北京时间 10:00 -> A 股开盘；港股 10:00 也开盘；美股纽约周日 21:00 未开盘
        Instant mondayMorningCn = Instant.parse("2026-12-28T02:00:00Z");
        assertThat(calendar.evaluate(Market.CN_A, mondayMorningCn).open()).isTrue();
        assertThat(calendar.evaluate(Market.HK, mondayMorningCn).open()).isTrue();
        assertThat(calendar.evaluate(Market.US, mondayMorningCn).open()).isFalse();

        MockMarketFeed mock = new MockMarketFeed(
                List.of(new CnAShareRule(), new CnEtfRule(), new HkEquityRule(), new UsEquityRule()));
        for (Instrument ins : INS) {
            MarketTick t1 = mock.nextTick(ins);
            MarketTick t2 = mock.nextTick(ins);
            assertThat(t2.cumulativeVolume()).isGreaterThan(t1.cumulativeVolume());
            assertThat(t1.bids()).hasSize(5);
            assertThat(t1.asks()).hasSize(5);
            // 买卖盘口不能交叉
            assertThat(t1.bids().getFirst().priceFixed()).isLessThan(t1.asks().getFirst().priceFixed());
            // 美股价格满足 0.01 最小报价对齐
            if (ins.market() == Market.US) {
                assertThat(t1.lastPriceFixed() % 100).isZero();
            }
        }
    }
}
