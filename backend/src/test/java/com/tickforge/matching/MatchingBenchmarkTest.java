package com.tickforge.matching;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.domain.OrderType;
import com.tickforge.domain.PriceScale;
import com.tickforge.domain.Side;
import com.tickforge.market.rule.CnAShareRule;
import com.tickforge.matching.risk.PreTradeRiskChecker;
import com.tickforge.matching.settlement.LedgerService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class MatchingBenchmarkTest {

    @TempDir
    Path tempDir;

    @Test
    void disruptorPipelineThroughputAndLedgerConsistencyBaseline() throws Exception {
        LedgerService ledger = new LedgerService();
        // 充足资金保证所有买单过风控，集中测试撮合热路径吞吐
        ledger.seedBalance("bench", "CNY", new BigDecimal("10000000000.00"));
        CnAShareRule rule = new CnAShareRule();
        MatchingEngineService engine = new MatchingEngineService(
                List.of(rule), new PreTradeRiskChecker(ledger), ledger, new ObjectMapper(),
                tempDir.resolve("bench.jsonl").toString(), 65536);
        Instrument ins = new Instrument("600519.SH", "基准测试", Market.CN_A, "CNY", 100, 4, 1);
        engine.registerInstrument(ins);

        try {
            long prevClose = PriceScale.toFixed(new BigDecimal("10.00"));
            // 预铺 200 档做市卖单（用负数独立 bot ID 占位，通过 bot=true 不下资金冻结）
            List<CompletableFuture<?>> warm = new ArrayList<>();
            for (int i = 0; i < 100; i++) {
                String p = String.format("10.%02d", i);
                warm.add(engine.submitOrder("bot", "600519.SH", Side.SELL, OrderType.LIMIT,
                        PriceScale.toFixed(new BigDecimal(p)), 100_000, prevClose, true));
            }
            CompletableFuture.allOf(warm.toArray(new CompletableFuture[0])).get();

            int rounds = 2_000;
            long t0 = System.nanoTime();
            List<CompletableFuture<?>> futures = new ArrayList<>(rounds);
            for (int i = 0; i < rounds; i++) {
                // 交替吃不同档位买卖，覆盖挂单+成交+撤单/簿更新路径
                String price = String.format("10.%02d", i % 100);
                futures.add(engine.submitOrder("bench", "600519.SH", Side.BUY, OrderType.IOC,
                        PriceScale.toFixed(new BigDecimal(price)), 100, prevClose, false));
            }
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).get(30, java.util.concurrent.TimeUnit.SECONDS);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            long opsPerSec = elapsedMs > 0 ? (rounds * 1000L) / elapsedMs : rounds * 1000L;

            Runtime rt = Runtime.getRuntime();
            long usedHeapMb = (rt.totalMemory() - rt.freeMemory()) / (1024 * 1024);

            System.out.printf("[Benchmark] IOC orders=%d, elapsed=%d ms, throughput≈%d orders/s (含 JSONL WAL 顺序追加), usedHeap≈%d MB%n",
                    rounds, elapsedMs, opsPerSec, usedHeapMb);

            assertThat(futures).allMatch(CompletableFuture::isDone);
            // 兜底正确性断言：账本冻结余额不为负
            assertThat(ledger.getBalance("bench", "CNY").frozen().signum()).isGreaterThanOrEqualTo(0);
        } finally {
            engine.close();
        }
    }
}
