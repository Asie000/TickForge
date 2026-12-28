package com.tickforge.market;

import com.tickforge.domain.Instrument;
import com.tickforge.domain.Market;

import java.util.Locale;

/**
 * 统一标的编码（600519.SH / 00700.HK / AAPL.US）与外部行情代码互转
 */
public final class SymbolMapper {

    private SymbolMapper() {
    }

    public static Market inferMarket(String symbol) {
        String s = symbol.toUpperCase(Locale.ROOT);
        if (s.endsWith(".HK")) {
            return Market.HK;
        }
        if (s.endsWith(".US")) {
            return Market.US;
        }
        if (s.endsWith(".SH") || s.endsWith(".SZ") || s.endsWith(".BJ")) {
            return isEtfCode(codeOf(s)) ? Market.CN_ETF : Market.CN_A;
        }
        throw new IllegalArgumentException("Unrecognized symbol suffix: " + symbol);
    }

    public static boolean isEtfCode(String code) {
        return code.startsWith("5") || code.startsWith("15") || code.startsWith("16");
    }

    public static String codeOf(String symbol) {
        int dot = symbol.indexOf('.');
        return (dot >= 0 ? symbol.substring(0, dot) : symbol).toUpperCase(Locale.ROOT);
    }

    public static String defaultCurrency(Market market) {
        return switch (market) {
            case CN_A, CN_ETF -> "CNY";
            case HK -> "HKD";
            case US -> "USD";
        };
    }

    public static long defaultLotSize(Market market) {
        return switch (market) {
            case CN_A, CN_ETF, HK -> 100L; // 港股每手股数标的各异，已知标的在预置表里覆盖
            case US -> 1L;
        };
    }

    public static int defaultTPlus(Market market) {
        return switch (market) {
            case CN_A -> 1;
            case CN_ETF -> 1;
            case HK, US -> 0;
        };
    }

    public static Instrument defaultInstrument(String symbol, String name) {
        String s = symbol.toUpperCase(Locale.ROOT);
        Market market = inferMarket(s);
        return new Instrument(s, name == null || name.isBlank() ? codeOf(s) : name, market,
                defaultCurrency(market), defaultLotSize(market), 4, defaultTPlus(market));
    }

    public static String toTencentCode(String symbol) {
        String s = symbol.toUpperCase(Locale.ROOT);
        String code = codeOf(s);
        if (s.endsWith(".SH")) {
            return "sh" + code;
        }
        if (s.endsWith(".SZ")) {
            return "sz" + code;
        }
        if (s.endsWith(".BJ")) {
            return "bj" + code;
        }
        if (s.endsWith(".HK")) {
            return "hk" + code;
        }
        if (s.endsWith(".US")) {
            return "us" + code;
        }
        throw new IllegalArgumentException("Unsupported symbol for Tencent: " + symbol);
    }

    /**
     * 东财 secid；美股同时给出 105(Nasdaq) 与 106(NYSE)，东财自动只返回存在的那个
     */
    public static String[] toEastMoneySecids(String symbol) {
        String s = symbol.toUpperCase(Locale.ROOT);
        String code = codeOf(s);
        if (s.endsWith(".SH")) {
            return new String[]{"1." + code};
        }
        if (s.endsWith(".SZ") || s.endsWith(".BJ")) {
            return new String[]{"0." + code};
        }
        if (s.endsWith(".HK")) {
            return new String[]{"116." + code};
        }
        if (s.endsWith(".US")) {
            return new String[]{"105." + code, "106." + code};
        }
        throw new IllegalArgumentException("Unsupported symbol for EastMoney: " + symbol);
    }
}
