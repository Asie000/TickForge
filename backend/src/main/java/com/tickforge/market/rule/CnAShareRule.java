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
 * A 股默认交易规则（费率与涨跌幅均支持构造注入配置）
 */
@Component
public class CnAShareRule implements MarketRule {

    private static final long TICK_SIZE_FIXED = 100L; // 0.01 元 * 10^4

    private final BigDecimal commissionRate;
    private final BigDecimal minCommission;
    private final BigDecimal sellStampDutyRate;
    private final BigDecimal transferFeeRate;

    public CnAShareRule() {
        this(
                new BigDecimal("0.00025"),
                new BigDecimal("5.00"),
                new BigDecimal("0.0005"),
                new BigDecimal("0.00001")
        );
    }

    public CnAShareRule(
            BigDecimal commissionRate,
            BigDecimal minCommission,
            BigDecimal sellStampDutyRate,
            BigDecimal transferFeeRate
    ) {
        this.commissionRate = commissionRate;
        this.minCommission = minCommission;
        this.sellStampDutyRate = sellStampDutyRate;
        this.transferFeeRate = transferFeeRate;
    }

    @Override
    public Market market() {
        return Market.CN_A;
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
        BigDecimal upper = PriceScale.toBigDecimal(prevCloseFixed)
                .multiply(BigDecimal.ONE.add(ratio))
                .setScale(2, RoundingMode.HALF_UP);
        return PriceScale.toFixed(upper);
    }

    @Override
    public long lowerLimitFixed(Instrument instrument, long prevCloseFixed) {
        if (prevCloseFixed <= 0) {
            return 0L;
        }
        BigDecimal ratio = limitRatio(instrument);
        BigDecimal lower = PriceScale.toBigDecimal(prevCloseFixed)
                .multiply(BigDecimal.ONE.subtract(ratio))
                .setScale(2, RoundingMode.HALF_UP);
        return PriceScale.toFixed(lower);
    }

    @Override
    public OrderCheckResult validateOrder(
            Instrument instrument,
            Side side,
            OrderType orderType,
            long priceFixed,
            long qty,
            long prevCloseFixed
    ) {
        if (qty <= 0) {
            return OrderCheckResult.reject("INVALID_QTY");
        }
        // A 股买入须按整手申报；卖出允许携带零股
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
        if (priceFixed % tickSizeFixed(priceFixed) != 0) {
            return OrderCheckResult.reject("INVALID_TICK_SIZE");
        }

        if (prevCloseFixed > 0) {
            long upper = upperLimitFixed(instrument, prevCloseFixed);
            long lower = lowerLimitFixed(instrument, prevCloseFixed);
            if (priceFixed > upper || priceFixed < lower) {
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
        BigDecimal commission = cumulativeAmount.multiply(commissionRate).max(minCommission)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal transferFee = cumulativeAmount.multiply(transferFeeRate)
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal stampDuty = side == Side.SELL
                ? cumulativeAmount.multiply(sellStampDutyRate).setScale(2, RoundingMode.HALF_UP)
                : BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        return commission.add(transferFee).add(stampDuty);
    }

    private BigDecimal limitRatio(Instrument instrument) {
        String upperSymbol = instrument.symbol().toUpperCase(Locale.ROOT);
        String upperName = instrument.name() == null ? "" : instrument.name().toUpperCase(Locale.ROOT);
        if (upperName.startsWith("ST") || upperName.startsWith("*ST")
                || upperName.startsWith("SST") || upperName.startsWith("S*ST")) {
            return new BigDecimal("0.05");
        }
        if (upperSymbol.startsWith("300") || upperSymbol.startsWith("301")
                || upperSymbol.startsWith("688") || upperSymbol.startsWith("689")) {
            return new BigDecimal("0.20");
        }
        if (upperSymbol.endsWith(".BJ") || upperSymbol.startsWith("920")
                || upperSymbol.startsWith("8") || upperSymbol.startsWith("4")) {
            return new BigDecimal("0.30");
        }
        return new BigDecimal("0.10");
    }
}
