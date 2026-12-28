package com.tickforge.matching.settlement;

import java.math.BigDecimal;

public record TradeSettlement(
        long buyOrderId,
        long sellOrderId,
        long priceFixed,
        long qty,
        BigDecimal buyerFeeDelta,
        BigDecimal sellerFeeDelta
) {
}
