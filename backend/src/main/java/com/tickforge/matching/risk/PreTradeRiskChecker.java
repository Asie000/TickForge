package com.tickforge.matching.risk;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.Side;
import com.tickforge.market.rule.MarketRule;
import com.tickforge.market.rule.OrderCheckResult;
import com.tickforge.matching.settlement.LedgerService;
import org.springframework.stereotype.Component;

@Component
public class PreTradeRiskChecker {

    private final LedgerService ledgerService;

    public PreTradeRiskChecker(LedgerService ledgerService) {
        this.ledgerService = ledgerService;
    }

    public OrderCheckResult checkAndFreeze(
            long orderId,
            String accountId,
            Instrument instrument,
            MarketRule rule,
            Side side,
            OrderType orderType,
            long priceFixed,
            long prevCloseFixed,
            long qty,
            boolean bot
    ) {
        OrderCheckResult ruleCheck = rule.validateOrder(instrument, side, orderType, priceFixed, qty, prevCloseFixed);
        if (!ruleCheck.allowed()) {
            return ruleCheck;
        }
        if (bot) {
            return OrderCheckResult.ok();
        }
        long freezePrice = orderType == OrderType.MARKET && side == Side.BUY
                ? rule.marketBuyFreezePriceFixed(instrument, prevCloseFixed, prevCloseFixed)
                : priceFixed;
        return ledgerService.freezeForOrder(orderId, accountId, instrument, side, freezePrice, qty, rule);
    }
}
