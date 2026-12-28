package com.tickforge.controller;

import com.tickforge.domain.Market;
import com.tickforge.persistence.TradingRuntimeService;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.util.Map;

@RestController
@RequestMapping("/api/account")
public class AccountController {

    private final TradingRuntimeService runtime;

    public AccountController(TradingRuntimeService runtime) {
        this.runtime = runtime;
    }

    @GetMapping
    public TradingRuntimeService.AccountSummary account(@RequestParam(required = false) String accountId) {
        return runtime.accountSummary(accountId);
    }

    @PostMapping("/settle/{market}")
    public TradingRuntimeService.AccountSummary settle(@PathVariable String market,
                                                       @RequestParam(required = false) String accountId) {
        if (!runtime.isAllowManualSettle()) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "手动 T+1 日结未开启（仅测试用途，需显式配置 tickforge.account.allow-manual-settle=true）");
        }
        Market m = Market.valueOf(market.toUpperCase(java.util.Locale.ROOT));
        runtime.settleDayEndNow(m);
        return runtime.accountSummary(accountId);
    }

    @GetMapping("/fx")
    public Map<String, BigDecimal> fxRates() {
        return runtime.accountSummary(null).fxRates();
    }
}
