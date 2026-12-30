package com.tickforge.controller;

import com.tickforge.domain.OrderType;
import com.tickforge.matching.event.CommandResult;
import com.tickforge.persistence.OrderView;
import com.tickforge.persistence.TradingRuntimeService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class OrderController {

    public record SubmitOrderRequest(
            String accountId, String symbol, String side, String orderType, BigDecimal price, Long qty
    ) {
    }

    private final TradingRuntimeService runtime;

    public OrderController(TradingRuntimeService runtime) {
        this.runtime = runtime;
    }

    @PostMapping("/orders")
    public TradingRuntimeService.OrderSubmitResponse submit(@RequestBody SubmitOrderRequest req) {
        if (req.symbol() == null || req.symbol().isBlank()) {
            throw new IllegalArgumentException("symbol 不能为空");
        }
        if (req.side() == null || req.orderType() == null) {
            throw new IllegalArgumentException("side / orderType 不能为空");
        }
        OrderType typeEnum;
        try {
            typeEnum = OrderType.valueOf(req.orderType().trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("orderType 仅支持 LIMIT / MARKET / IOC / FOK");
        }
        if (req.qty() == null || req.qty() <= 0) {
            throw new IllegalArgumentException("qty 必须为正整数");
        }
        if (req.price() != null && req.price().signum() <= 0) {
            throw new IllegalArgumentException("price 必须为正数");
        }
        if (typeEnum != OrderType.MARKET && req.price() == null) {
            throw new IllegalArgumentException("非市价单（LIMIT/IOC/FOK）必须提供正数 price");
        }
        return runtime.submitOrder(req.accountId(), req.symbol(), req.side(), req.orderType(), req.price(), req.qty());
    }

    @PostMapping("/orders/{orderId}/cancel")
    public Map<String, Object> cancel(@PathVariable long orderId,
                                      @RequestParam(required = false) String symbol) {
        String sym = symbol == null || symbol.isBlank() ? null : symbol.trim();
        if (sym == null) {
            // 先查内存跟踪器（永不淘汰挂单），未命中再按主键查 SQLite，不受最近 N 条订单列表限制
            sym = runtime.resolveOrderSymbol(orderId);
            if (sym == null) {
                throw new IllegalArgumentException("未找到订单 " + orderId);
            }
        }
        CommandResult cr = runtime.cancelOrder(sym, orderId);
        return Map.of(
                "success", cr.success(),
                "orderId", orderId,
                "rejectReason", cr.rejectReason() == null ? "" : cr.rejectReason(),
                "status", cr.cancelResult() != null ? "CANCELED" : "NOT_CANCELED"
        );
    }

    @PostMapping("/orders/cancel-all")
    public Map<String, Object> cancelAll(@RequestParam(required = false) String symbol) {
        String filterSym = (symbol == null || symbol.isBlank()) ? null : symbol.trim().toUpperCase(java.util.Locale.ROOT);
        List<OrderView> active = runtime.listOrders(filterSym, null, 500).stream()
                .filter(o -> "NEW".equals(o.status()) || "PARTIALLY_FILLED".equals(o.status()) || "PENDING_NEW".equals(o.status()))
                .toList();
        int canceled = 0;
        int failed = 0;
        List<Long> canceledIds = new java.util.ArrayList<>();
        for (OrderView o : active) {
            try {
                CommandResult cr = runtime.cancelOrder(o.symbol(), o.orderId());
                if (cr.success() && cr.cancelResult() != null) {
                    canceled++;
                    canceledIds.add(o.orderId());
                } else {
                    failed++;
                }
            } catch (Exception e) {
                failed++;
            }
        }
        return Map.of("total", active.size(), "canceled", canceled, "failed", failed, "canceledIds", canceledIds);
    }

    @GetMapping("/orders")
    public List<OrderView> orders(@RequestParam(required = false) String symbol,
                                  @RequestParam(required = false) String status,
                                  @RequestParam(defaultValue = "100") int limit) {
        return runtime.listOrders(symbol, status, Math.min(1000, Math.max(1, limit)));
    }

    @GetMapping("/trades")
    public List<Map<String, Object>> trades(@RequestParam(required = false) String symbol,
                                            @RequestParam(defaultValue = "100") int limit) {
        return runtime.listTradesFromDb(symbol, Math.min(1000, Math.max(1, limit)));
    }
}
