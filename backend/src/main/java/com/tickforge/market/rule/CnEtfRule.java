package com.tickforge.market.rule;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.PriceScale;
import com.tickforge.domain.Side;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Locale;

/**
 * 场内 ETF 规则：最小报价 0.001 元、100 份一手、多数 T+1（跨境/债券/黄金由 instrument.tPlus 决定）、免印花税。
 */
@Component
public class CnEtfRule implements MarketRule {

    private static final long TICK_SIZE_FIXED = 10L; // 0.001 * 10^4

    private final BigDecimal commissionRate;
    private final BigDecimal minCommission;

    public CnEtfRule() {
        this(new BigDecimal("0.0002"), new BigDecimal("5.00"));
    }

    public CnEtfRule(BigDecimal commissionRate, BigDecimal minCommission) {
        this.commissionRate = commissionRate;
        this.minCommission = minCommission;
    }

    @Override
    public Market market() {
        return Market.CN_ETF;
    }

    @Override
    public long tickSizeFixed(long priceFixed) {
        return TICK_SIZE_FIXED;
    }

    @Override
    public long upperLimitFixed(Instrument instrument, long prevCloseFixed) {
        if (prevCloseFixed <= 0) {
            return 0L;
        }
        BigDecimal ratio = limitRatio(instrument);
        return PriceScale.toFixed(PriceScale.toBigDecimal(prevCloseFixed)
                .multiply(BigDecimal.ONE.add(ratio)).setScale(3, RoundingMode.HALF_UP));
    }

    @Override
    public long lowerLimitFixed(Instrument instrument, long prevCloseFixed) {
        if (prevCloseFixed <= 0) {
            return 0L;
        }
        BigDecimal ratio = limitRatio(instrument);
        return PriceScale.toFixed(PriceScale.toBigDecimal(prevCloseFixed)
                .multiply(BigDecimal.ONE.subtract(ratio)).setScale(3, RoundingMode.HALF_UP));
    }

    @Override
    public OrderCheckResult validateOrder(Instrument instrument, Side side, OrderType orderType,
                                          long priceFixed, long qty, long prevCloseFixed) {
        if (qty <= 0) {
            return OrderCheckResult.reject("INVALID_QTY");
        }
        if (side == Side.BUY && qty % instrument.lotSize() != 0) {
            return OrderCheckResult.reject("INVALID_LOT_SIZE");
        }
        if (orderType == OrderType.MARKET) {
            if (side == Side.BUY && prevCloseFixed <= 0) {
                return OrderCheckResult.reject("MISSING_REF_PRICE_FOR_MARKET_BUY");
            }
            return OrderCheckResult.ok();
        }
        if (priceFixed <= 0) {
            return OrderCheckResult.reject("INVALID_PRICE");
        }
        if (priceFixed % TICK_SIZE_FIXED != 0) {
            return OrderCheckResult.reject("INVALID_TICK_SIZE");
        }
        if (prevCloseFixed > 0) {
            if (priceFixed > upperLimitFixed(instrument, prevCloseFixed)
                    || priceFixed < lowerLimitFixed(instrument, prevCloseFixed)) {
                return OrderCheckResult.reject("PRICE_OUT_OF_LIMIT");
            }
        }
        return OrderCheckResult.ok();
    }

    @Override
    public BigDecimal calculateFee(Side side, BigDecimal cumulativeAmount) {
        if (cumulativeAmount.signum() <= 0) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        return cumulativeAmount.multiply(commissionRate).max(minCommission)
                .setScale(2, RoundingMode.HALF_UP);
    }

    private BigDecimal limitRatio(Instrument instrument) {
        String code = instrument.symbol().toUpperCase(Locale.ROOT);
        // 科创板 ETF（588/589）与创业板 ETF（159 开头）涨跌幅均为 ±20%，其余场内 ETF 默认 ±10%
        if (code.startsWith("588") || code.startsWith("589") || code.startsWith("159")) {
            return new BigDecimal("0.20");
        }
        return new BigDecimal("0.10");
    }
}
