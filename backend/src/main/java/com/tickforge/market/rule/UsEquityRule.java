package com.tickforge.market.rule;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.Side;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 美股规则：1 股起买、T+0（tPlus=0）、无日涨跌停、最小报价 $1 以上为 0.01（低价股 0.0001）。
 */
@Component
public class UsEquityRule implements MarketRule {

    private final BigDecimal commissionPerShare;
    private final BigDecimal minCommission;
    private final BigDecimal secSellFeeRate;

    public UsEquityRule() {
        this(new BigDecimal("0.005"), new BigDecimal("1.00"), new BigDecimal("0.0000207"));
    }

    public UsEquityRule(BigDecimal commissionPerShare, BigDecimal minCommission, BigDecimal secSellFeeRate) {
        this.commissionPerShare = commissionPerShare;
        this.minCommission = minCommission;
        this.secSellFeeRate = secSellFeeRate;
    }

    @Override
    public Market market() {
        return Market.US;
    }

    @Override
    public long tickSizeFixed(long priceFixed) {
        // $1 以上最小报价 0.01（100 定点单位），低价股 0.0001（1 定点单位）
        return priceFixed >= 10_000L ? 100L : 1L;
    }

    @Override
    public long upperLimitFixed(Instrument instrument, long prevCloseFixed) {
        return 0L;
    }

    @Override
    public long lowerLimitFixed(Instrument instrument, long prevCloseFixed) {
        return 0L;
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
        if (priceFixed % tickSizeFixed(priceFixed) != 0) {
            return OrderCheckResult.reject("INVALID_TICK_SIZE");
        }
        return OrderCheckResult.ok();
    }

    @Override
    public BigDecimal calculateFee(Side side, BigDecimal cumulativeAmount) {
        return calculateFee(side, cumulativeAmount, 0L);
    }

    @Override
    public BigDecimal calculateFee(Side side, BigDecimal cumulativeAmount, long cumulativeQty) {
        if (cumulativeAmount.signum() <= 0) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal commission = cumulativeQty > 0
                ? commissionPerShare.multiply(BigDecimal.valueOf(cumulativeQty)).max(minCommission)
                : cumulativeAmount.multiply(new BigDecimal("0.0002")).max(minCommission);
        BigDecimal secFee = side == Side.SELL ? cumulativeAmount.multiply(secSellFeeRate) : BigDecimal.ZERO;
        return commission.add(secFee).setScale(2, RoundingMode.HALF_UP);
    }
}
