package com.tickforge.market;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;
import com.tickforge.market.bar.KlineHistoryService;
import com.tickforge.market.bar.RealTimeBarAggregator;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class KlineHistoryParsingTest {

    @Test
    void tencentMinuteAndDailyParsingUsesCorrectFieldsAndShareVolume() throws Exception {
        KlineHistoryService svc = new KlineHistoryService(new ObjectMapper(), new RealTimeBarAggregator());
        Instrument moutai = new Instrument("600519.SH", "贵州茅台", Market.CN_A, "CNY", 100, 4, 1);

        String m5Json = "{\"code\":0,\"data\":{\"sh600519\":{\"m5\":["
                + "[\"202612251450\",\"1534.06\",\"1534.39\",\"1534.99\",\"1532.87\",\"617.00\",{},\"0.49\"],"
                + "[\"202612251455\",\"1534.50\",\"1532.56\",\"1535.00\",\"1532.01\",\"1033.00\",{},\"0.83\"]]}}}";
        List<RealTimeBarAggregator.BarPoint> m5 = svc.parseTencentMinute(moutai, "5m", m5Json);
        assertThat(m5).hasSize(2);
        assertThat(m5.get(0).barTime()).isEqualTo("2026-12-25 14:50:00");
        assertThat(m5.get(0).open()).isEqualByComparingTo("1534.06");
        assertThat(m5.get(0).close()).isEqualByComparingTo("1534.39");
        assertThat(m5.get(0).volume()).isEqualTo(61_700L); // 617 手 -> 股

        // A股前复权用 qfqday，字段顺序 [date, open, close, high, low, vol手]
        String dayJson = "{\"code\":0,\"data\":{\"sh600519\":{\"qfqday\":["
                + "[\"2026-12-24\",\"1529.570\",\"1526.750\",\"1538.000\",\"1518.000\",\"20362.000\"]]}}}";
        List<RealTimeBarAggregator.BarPoint> daily = svc.parseTencentDaily(moutai, "sh600519", dayJson);
        assertThat(daily.get(0).open()).isEqualByComparingTo("1529.57");
        assertThat(daily.get(0).high()).isEqualByComparingTo("1538.00");
        assertThat(daily.get(0).low()).isEqualByComparingTo("1518.00");
        assertThat(daily.get(0).close()).isEqualByComparingTo("1526.75");
        assertThat(daily.get(0).volume()).isEqualTo(2_036_200L);

        // 港股用 day 字段，成交量已是股不乘 100
        Instrument tencent = new Instrument("00700.HK", "腾讯控股", Market.HK, "HKD", 100, 4, 0);
        String hkJson = "{\"code\":0,\"data\":{\"hk00700\":{\"day\":[[\"2026-12-24\",\"356.8\",\"359.0\",\"361.6\",\"355.8\",\"10113183.0\"]]}}}";
        List<RealTimeBarAggregator.BarPoint> hk = svc.parseTencentDaily(tencent, "hk00700", hkJson);
        assertThat(hk.get(0).volume()).isEqualTo(10_113_183L);
    }
}
