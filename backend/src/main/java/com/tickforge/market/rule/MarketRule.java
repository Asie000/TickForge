package com.tickforge.market.rule;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.PriceScale;
import com.tickforge.domain.Side;

import java.math.BigDecimal;

public interface MarketRule {

    Market market();

    long tickSizeFixed(long priceFixed);

    /**
     * 无涨跌停市场返回 0L
     */
    long upperLimitFixed(Instrument instrument, long prevCloseFixed);

    long lowerLimitFixed(Instrument instrument, long prevCloseFixed);

    OrderCheckResult validateOrder(
            Instrument instrument,
            Side side,
            OrderType orderType,
            long priceFixed,
            long qty,
            long prevCloseFixed
    );

    /**
     * 计算单笔委托累计成交金额对应的总费用（佣金、印花税、过户费等）
     */
    BigDecimal calculateFee(Side side, BigDecimal cumulativeAmount);

    /**
     * 需要按股计佣的市场（如美股）可重载此接口；默认退化为按金额计费。
     */
    default BigDecimal calculateFee(Side side, BigDecimal cumulativeAmount, long cumulativeQty) {
        return calculateFee(side, cumulativeAmount);
    }

    /**
     * 市价买入冻结价格：有日涨跌停的市场用涨停价封顶；无涨跌停市场（HK/US）按参考价上浮安全垫计算。
     */
    default long marketBuyFreezePriceFixed(Instrument instrument, long prevCloseFixed, long refPriceFixed) {
        long upper = upperLimitFixed(instrument, prevCloseFixed);
        if (upper > 0L) {
            return upper;
        }
        long base = refPriceFixed > 0L ? refPriceFixed : prevCloseFixed;
        if (base <= 0L) {
            return 0L;
        }
        BigDecimal buffered = PriceScale.toBigDecimal(base)
                .multiply(new BigDecimal("1.05"))
                .setScale(4, java.math.RoundingMode.CEILING);
        long raw = PriceScale.toFixed(buffered);
        long tick = tickSizeFixed(raw);
        return ((raw + tick - 1L) / tick) * tick;
    }
}
