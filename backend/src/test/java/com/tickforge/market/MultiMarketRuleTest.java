package com.tickforge.market;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.PriceScale;
import com.tickforge.domain.Side;
import com.tickforge.market.rule.CnEtfRule;
import com.tickforge.market.rule.HkEquityRule;
import com.tickforge.market.rule.UsEquityRule;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class MultiMarketRuleTest {

    private static long px(String s) {
        return PriceScale.toFixed(new BigDecimal(s));
    }

    private static final Instrument ETF =
            new Instrument("510300.SH", "沪深300ETF", Market.CN_ETF, "CNY", 100, 4, 1);
    private static final Instrument TENCENT =
            new Instrument("00700.HK", "腾讯控股", Market.HK, "HKD", 100, 4, 0);
    private static final Instrument APPLE =
            new Instrument("AAPL.US", "苹果", Market.US, "USD", 1, 4, 0);

    @Test
    void cnEtfUsesThousandthTickAndNoStampDuty() {
        CnEtfRule rule = new CnEtfRule();
        assertThat(rule.tickSizeFixed(px("3.978"))).isEqualTo(10L); // 0.001 元
        assertThat(rule.validateOrder(ETF, Side.BUY, OrderType.LIMIT, px("3.978"), 100, px("4.00")).allowed()).isTrue();
        assertThat(rule.validateOrder(ETF, Side.BUY, OrderType.LIMIT, px("3.9785"), 100, px("4.00")).reason())
                .isEqualTo("INVALID_TICK_SIZE");
        // 10 元涨跌幅按三位小数处理（3.978 -> 4.376 / 3.580）
        assertThat(rule.upperLimitFixed(ETF, px("3.978"))).isEqualTo(px("4.376"));
        // 买 1000 元：佣金万二=0.2，最低 5 元；无印花税、无过户费
        assertThat(rule.calculateFee(Side.BUY, new BigDecimal("1000"), 1000)).isEqualByComparingTo("5.00");
        assertThat(rule.calculateFee(Side.SELL, new BigDecimal("100000"), 100000)).isEqualByComparingTo("20.00");
    }

    @Test
    void hkEquityDynamicTickSizeLotSizeAndStampDutyCeiling() {
        HkEquityRule rule = new HkEquityRule();
        assertThat(PriceScale.toBigDecimal(rule.tickSizeFixed(px("359.00")))).isEqualByComparingTo("0.20");
        assertThat(PriceScale.toBigDecimal(rule.tickSizeFixed(px("15.00")))).isEqualByComparingTo("0.02");
        assertThat(PriceScale.toBigDecimal(rule.tickSizeFixed(px("3.00")))).isEqualByComparingTo("0.01");

        assertThat(rule.validateOrder(TENCENT, Side.BUY, OrderType.LIMIT, px("359.00"), 100, 0L).allowed()).isTrue();
        assertThat(rule.validateOrder(TENCENT, Side.BUY, OrderType.LIMIT, px("359.05"), 100, 0L).reason())
                .isEqualTo("INVALID_TICK_SIZE");
        // 港股买入非整手拒单，卖出碎股允许，无日涨跌停限制（359 涨跌超 30% 仍可报）
        assertThat(rule.validateOrder(TENCENT, Side.BUY, OrderType.LIMIT, px("359.00"), 50, 0L).reason())
                .isEqualTo("INVALID_LOT_SIZE");
        assertThat(rule.validateOrder(TENCENT, Side.SELL, OrderType.LIMIT, px("359.00"), 30, 0L).allowed()).isTrue();
        assertThat(rule.validateOrder(TENCENT, Side.BUY, OrderType.LIMIT, px("500.00"), 100, px("359.00")).allowed()).isTrue();
        assertThat(rule.upperLimitFixed(TENCENT, px("359.00"))).isZero();

        // 成交额 35900 港元：印花税 35.9 向上取整 36；交易+征费 0.0000835*35900≈3.00；佣金 max(10.77, 3)=10.77
        assertThat(rule.calculateFee(Side.BUY, new BigDecimal("35900.00"))).isEqualByComparingTo("49.77");

        // 港股无涨跌停，市价买入冻结价按参考价上浮 5% 并向上对齐 tick
        long freeze = rule.marketBuyFreezePriceFixed(TENCENT, 0L, px("359.00"));
        assertThat(PriceScale.toBigDecimal(freeze)).isGreaterThan(new BigDecimal("376.95"));
    }

    @Test
    void usEquityOneShareTickAndPerShareCommission() {
        UsEquityRule rule = new UsEquityRule();
        assertThat(rule.validateOrder(APPLE, Side.BUY, OrderType.LIMIT, px("345.67"), 1, px("342.43")).allowed()).isTrue();
        assertThat(rule.validateOrder(APPLE, Side.BUY, OrderType.LIMIT, px("345.678"), 1, px("342.43")).reason())
                .isEqualTo("INVALID_TICK_SIZE");
        // 低价股 <$1 允许 4 位小数报价
        assertThat(rule.validateOrder(APPLE, Side.BUY, OrderType.LIMIT, px("0.5678"), 10, 0L).allowed()).isTrue();
        assertThat(rule.upperLimitFixed(APPLE, px("345.00"))).isZero();
        // 100 股佣金 $0.005*100=$0.5，最低 $1.00；卖出加 SEC 规费
        assertThat(rule.calculateFee(Side.BUY, new BigDecimal("34500"), 100)).isEqualByComparingTo("1.00");
        assertThat(rule.calculateFee(Side.BUY, new BigDecimal("1000000"), 1000)).isEqualByComparingTo("5.00");
    }
}
