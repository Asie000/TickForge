package com.tickforge.market.rule;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.PriceScale;
import com.tickforge.domain.Side;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 港股规则：T+0 回转（instrument.tPlus=0）、按股价区间动态最小变动价位、买入整手/卖出可碎股、
 * 无日涨跌停；印花税按成交额 0.1% 向上取整到港元整数，另含交易费、征费与佣金（参数均可配置）。
 */
@Component
public class HkEquityRule implements MarketRule {

    private final BigDecimal stampDutyRate;
    private final BigDecimal tradingFeeRate;
    private final BigDecimal sfcLevyRate;
    private final BigDecimal commissionRate;
    private final BigDecimal minCommission;

    public HkEquityRule() {
        this(new BigDecimal("0.001"), new BigDecimal("0.0000565"), new BigDecimal("0.000027"),
                new BigDecimal("0.0003"), new BigDecimal("3.00"));
    }

    public HkEquityRule(BigDecimal stampDutyRate, BigDecimal tradingFeeRate, BigDecimal sfcLevyRate,
                        BigDecimal commissionRate, BigDecimal minCommission) {
        this.stampDutyRate = stampDutyRate;
        this.tradingFeeRate = tradingFeeRate;
        this.sfcLevyRate = sfcLevyRate;
        this.commissionRate = commissionRate;
        this.minCommission = minCommission;
    }

    @Override
    public Market market() {
        return Market.HK;
    }

    @Override
    public long tickSizeFixed(long priceFixed) {
        BigDecimal p = PriceScale.toBigDecimal(priceFixed);
        String tickStr;
        if (p.compareTo(new BigDecimal("0.25")) < 0) {
            tickStr = "0.001";
        } else if (p.compareTo(new BigDecimal("0.50")) < 0) {
            tickStr = "0.005";
        } else if (p.compareTo(new BigDecimal("10.00")) < 0) {
            tickStr = "0.01";
        } else if (p.compareTo(new BigDecimal("20.00")) < 0) {
            tickStr = "0.02";
        } else if (p.compareTo(new BigDecimal("100.00")) < 0) {
            tickStr = "0.05";
        } else if (p.compareTo(new BigDecimal("200.00")) < 0) {
            tickStr = "0.10";
        } else if (p.compareTo(new BigDecimal("500.00")) < 0) {
            tickStr = "0.20";
        } else if (p.compareTo(new BigDecimal("1000.00")) < 0) {
            tickStr = "0.50";
        } else if (p.compareTo(new BigDecimal("2000.00")) < 0) {
            tickStr = "1.00";
        } else if (p.compareTo(new BigDecimal("5000.00")) < 0) {
            tickStr = "2.00";
        } else {
            tickStr = "5.00";
        }
        return PriceScale.toFixed(new BigDecimal(tickStr));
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
        long tick = tickSizeFixed(priceFixed);
        // 按参考价所处区间校验申报价，避免跨档位边界误差（与本地档位 tick 一致即可）
        if (priceFixed % tick != 0) {
            return OrderCheckResult.reject("INVALID_TICK_SIZE");
        }
        return OrderCheckResult.ok();
    }

    @Override
    public BigDecimal calculateFee(Side side, BigDecimal cumulativeAmount) {
        if (cumulativeAmount.signum() <= 0) {
            return BigDecimal.ZERO.setScale(2, RoundingMode.HALF_UP);
        }
        BigDecimal stampDuty = cumulativeAmount.multiply(stampDutyRate).setScale(0, RoundingMode.CEILING);
        BigDecimal tradingAndLevy = cumulativeAmount.multiply(tradingFeeRate.add(sfcLevyRate))
                .setScale(2, RoundingMode.HALF_UP);
        BigDecimal commission = cumulativeAmount.multiply(commissionRate).max(minCommission)
                .setScale(2, RoundingMode.HALF_UP);
        return stampDuty.add(tradingAndLevy).add(commission).setScale(2, RoundingMode.HALF_UP);
    }
}
