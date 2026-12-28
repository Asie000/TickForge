package com.tickforge.matching.settlement;

import java.math.BigDecimal;

public record AccountBalance(String accountId, String currency, BigDecimal available, BigDecimal frozen) {
}
