package com.tickforge.matching;

import com.tickforge.domain.OrderStatus;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.PriceScale;
import com.tickforge.domain.Side;
import com.tickforge.matching.core.BookSnapshot;
import com.tickforge.matching.core.MatchResult;
import com.tickforge.matching.core.OrderBook;
import com.tickforge.matching.core.OrderNode;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;

class OrderBookTest {

    private static long px(String val) {
        return PriceScale.toFixed(new BigDecimal(val));
    }

    @Test
    void priceTimePriorityAndPartialFill() {
        OrderBook book = new OrderBook("600519.SH");

        book.processOrder(new OrderNode(1, "s1", "600519.SH", Side.SELL, OrderType.LIMIT, px("10.10"), 100, false, 1));
        book.processOrder(new OrderNode(2, "s2", "600519.SH", Side.SELL, OrderType.LIMIT, px("10.10"), 200, false, 2));
        book.processOrder(new OrderNode(3, "s3", "600519.SH", Side.SELL, OrderType.LIMIT, px("10.00"), 100, false, 3));

        MatchResult res = book.processOrder(
                new OrderNode(4, "b1", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.10"), 250, false, 4)
        );

        assertThat(res.finalStatus()).isEqualTo(OrderStatus.FILLED);
        assertThat(res.trades()).hasSize(3);
        assertThat(res.trades().get(0).sellOrderId()).isEqualTo(3);
        assertThat(res.trades().get(0).priceFixed()).isEqualTo(px("10.00"));
        assertThat(res.trades().get(1).sellOrderId()).isEqualTo(1);
        assertThat(res.trades().get(1).qty()).isEqualTo(100);
        assertThat(res.trades().get(2).sellOrderId()).isEqualTo(2);
        assertThat(res.trades().get(2).qty()).isEqualTo(50);

        BookSnapshot snap = book.snapshot(5);
        assertThat(snap.asks()).hasSize(1);
        assertThat(snap.asks().getFirst().totalVolume()).isEqualTo(150);
        assertThat(snap.asks().getFirst().orderCount()).isEqualTo(1);
    }

    @Test
    void cancelMiddleOrderRemovesFromQueueAndCleansEmptyLevel() {
        OrderBook book = new OrderBook("600519.SH");
        book.processOrder(new OrderNode(1, "b1", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.00"), 100, false, 1));
        book.processOrder(new OrderNode(2, "b2", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.00"), 200, false, 2));
        book.processOrder(new OrderNode(3, "b3", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.00"), 300, false, 3));

        OrderBook.CancelResult c2 = book.cancelOrder(2);
        assertThat(c2).isNotNull();
        assertThat(c2.canceledQty()).isEqualTo(200);
        assertThat(book.snapshot(5).bids().getFirst().totalVolume()).isEqualTo(400);
        assertThat(book.snapshot(5).bids().getFirst().orderCount()).isEqualTo(2);

        book.cancelOrder(1);
        book.cancelOrder(3);
        assertThat(book.snapshot(5).bids()).isEmpty();
        assertThat(book.cancelOrder(1)).isNull();
    }

    @Test
    void iocFokAndMarketOrderSemantics() {
        OrderBook book = new OrderBook("600519.SH");
        book.processOrder(new OrderNode(1, "bot", "600519.SH", Side.SELL, OrderType.LIMIT, px("10.00"), 100, true, 1));

        MatchResult fokFail = book.processOrder(
                new OrderNode(2, "u1", "600519.SH", Side.BUY, OrderType.FOK, px("10.00"), 200, false, 2)
        );
        assertThat(fokFail.finalStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(fokFail.trades()).isEmpty();
        assertThat(book.snapshot(5).asks().getFirst().totalVolume()).isEqualTo(100);

        MatchResult iocRes = book.processOrder(
                new OrderNode(3, "u1", "600519.SH", Side.BUY, OrderType.IOC, px("10.00"), 150, false, 3)
        );
        assertThat(iocRes.finalStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(iocRes.resting()).isFalse();
        assertThat(iocRes.canceledQty()).isEqualTo(50);
        assertThat(book.snapshot(5).bids()).isEmpty();

        MatchResult mktEmpty = book.processOrder(
                new OrderNode(4, "u1", "600519.SH", Side.BUY, OrderType.MARKET, 0L, 100, false, 4)
        );
        assertThat(mktEmpty.finalStatus()).isEqualTo(OrderStatus.CANCELED);
        assertThat(mktEmpty.canceledQty()).isEqualTo(100);
    }

    @Test
    void sellTakerMatchesHighestBidFirstAndMakerPartialFillKeepsQueueOrder() {
        OrderBook book = new OrderBook("600519.SH");
        book.processOrder(new OrderNode(1, "b1", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.00"), 100, false, 1));
        book.processOrder(new OrderNode(2, "b2", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.20"), 200, false, 2));
        book.processOrder(new OrderNode(3, "b3", "600519.SH", Side.BUY, OrderType.LIMIT, px("10.20"), 100, false, 3));

        MatchResult sell = book.processOrder(
                new OrderNode(4, "s1", "600519.SH", Side.SELL, OrderType.LIMIT, px("10.00"), 250, false, 4)
        );

        assertThat(sell.finalStatus()).isEqualTo(OrderStatus.FILLED);
        // 250 股 = 吃掉档位 2 的 200 股 + 档位 3 的 50 股，未轮到 10.00 档位
        assertThat(sell.trades().stream().map(t -> t.buyOrderId()).toList()).containsExactly(2L, 3L);
        assertThat(sell.trades()).extracting(t -> t.priceFixed())
                .containsExactly(px("10.20"), px("10.20"));
        assertThat(book.snapshot(5).bids()).hasSize(2);
        assertThat(book.snapshot(5).bids().getFirst().priceFixed()).isEqualTo(px("10.20"));
        assertThat(book.snapshot(5).bids().getFirst().totalVolume()).isEqualTo(50);
        assertThat(book.snapshot(5).lastTradePriceFixed()).isEqualTo(px("10.20"));
    }

    @Test
    void fokExactFillSucceedsAndDuplicateRestingOrderIdRejected() {
        OrderBook book = new OrderBook("600519.SH");
        book.processOrder(new OrderNode(1, "bot", "600519.SH", Side.SELL, OrderType.LIMIT, px("10.00"), 100, true, 1));

        MatchResult fok = book.processOrder(
                new OrderNode(2, "u1", "600519.SH", Side.BUY, OrderType.FOK, px("10.01"), 100, false, 2)
        );
        assertThat(fok.finalStatus()).isEqualTo(OrderStatus.FILLED);
        // 价格改善：按对手价 10.00 成交
        assertThat(fok.trades().getFirst().priceFixed()).isEqualTo(px("10.00"));

        // 挂单中的买单 ID=3，再用同 ID 下单应被拒且不影响原挂单
        book.processOrder(new OrderNode(3, "u2", "600519.SH", Side.BUY, OrderType.LIMIT, px("9.90"), 100, false, 3));
        MatchResult dup = book.processOrder(
                new OrderNode(3, "u3", "600519.SH", Side.BUY, OrderType.LIMIT, px("9.80"), 100, false, 4)
        );
        assertThat(dup.finalStatus()).isEqualTo(OrderStatus.REJECTED);
        assertThat(dup.rejectReason()).isEqualTo("DUPLICATE_ORDER_ID");
        assertThat(book.containsOrder(3)).isTrue();
        assertThat(book.snapshot(5).bids()).hasSize(1);
    }
}
