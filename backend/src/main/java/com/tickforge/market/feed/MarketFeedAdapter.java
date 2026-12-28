package com.tickforge.market.feed;

import com.tickforge.domain.Instrument;

import java.util.List;

public interface MarketFeedAdapter {

    String name();

    List<MarketTick> fetch(List<Instrument> instruments) throws Exception;
}
