package com.tickforge.quantlog;

import com.tickforge.quantlog.indicator.TechnicalIndicators;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.offset;

class TechnicalIndicatorsTest {

    @Test
    void smaEmaMacdRsiBollKnownValues() {
        double[] v = {1, 2, 3, 4, 5};
        double[] ma = TechnicalIndicators.sma(v, 3);
        assertThat(ma[0]).isNaN();
        assertThat(ma[2]).isEqualTo(2.0);
        assertThat(ma[3]).isEqualTo(3.0);
        assertThat(ma[4]).isEqualTo(4.0);

        double[] emaConst = TechnicalIndicators.ema(new double[]{10, 10, 10, 10}, 3);
        assertThat(emaConst[2]).isEqualTo(10.0);
        assertThat(emaConst[3]).isEqualTo(10.0);

        double[] flat = new double[40];
        java.util.Arrays.fill(flat, 20.0);
        double[][] macd = TechnicalIndicators.macd(flat, 12, 26, 9);
        assertThat(macd[0][35]).isEqualTo(0.0);
        assertThat(macd[1][35]).isEqualTo(0.0);
        assertThat(macd[2][35]).isEqualTo(0.0);

        double[] rising = new double[20];
        for (int i = 0; i < rising.length; i++) rising[i] = 10 + i;
        double[] rsiUp = TechnicalIndicators.rsi(rising, 14);
        assertThat(rsiUp[14]).isEqualTo(100.0);

        double[] falling = new double[20];
        for (int i = 0; i < falling.length; i++) falling[i] = 100 - i;
        double[] rsiDown = TechnicalIndicators.rsi(falling, 14);
        assertThat(rsiDown[14]).isEqualTo(0.0);

        double[][] boll = TechnicalIndicators.boll(flat, 20, 2.0);
        assertThat(boll[0][25]).isEqualTo(20.0);
        assertThat(boll[1][25]).isEqualTo(20.0, offset(1e-9));
        assertThat(boll[2][25]).isEqualTo(20.0, offset(1e-9));
    }
}
