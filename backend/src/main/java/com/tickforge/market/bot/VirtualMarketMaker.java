package com.tickforge.market.bot;

import com.tickforge.market.InstrumentCatalog;
import com.tickforge.market.feed.MarketTick;
import com.tickforge.matching.MatchingEngineService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 虚拟做市触发器：在 HYBRID_L1 模式下，将外部最新盘口送入撮合线程原子替换做市深度。
 * INTERNAL_BOOK 模式的标的自动跳过做市锚定，供多账户互撮或压测演练。
 */
@Component
public class VirtualMarketMaker {

    private final MatchingEngineService engine;
    private final InstrumentCatalog catalog;
    private final boolean enabled;
    private final int depthLevels;

    public VirtualMarketMaker(
            MatchingEngineService engine,
            InstrumentCatalog catalog,
            @Value("${tickforge.market.mm-enabled:true}") boolean enabled,
            @Value("${tickforge.market.mm-depth-levels:3}") int depthLevels
    ) {
        this.engine = engine;
        this.catalog = catalog;
        this.enabled = enabled;
        this.depthLevels = depthLevels;
    }

    public void onTick(MarketTick tick) {
        if (!enabled) {
            return;
        }
        if (!"HYBRID_L1".equalsIgnoreCase(catalog.liquidityMode(tick.symbol()))) {
            return;
        }
        engine.trySyncMarketMaker(tick, depthLevels);
    }
}
