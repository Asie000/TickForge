package com.tickforge.quantlog.journal;

import java.math.BigDecimal;
import java.util.List;

public final class JournalModels {

    private JournalModels() {
    }

    public static final List<String> EMOTION_TAGS =
            List.of("冷静", "顺势", "追高", "恐慌", "FOMO", "冲动", "抄底", "未标记");

    public record Entry(
            long id,
            Long tradeId,
            String symbol,
            String direction, // BUY / SELL
            BigDecimal price,
            long qty,
            String tradeDate,
            String thesis,
            String emotionTag,
            String reviewNote,
            String createdAt
    ) {
    }

    public record EntryRequest(
            Long tradeId,
            String symbol,
            String direction,
            BigDecimal price,
            Long qty,
            String tradeDate,
            String thesis,
            String emotionTag,
            String reviewNote
    ) {
    }

    public record RoundTrip(
            String symbol,
            long openEntryId,
            Long closeEntryId,
            String buyTime,
            String sellTime,
            BigDecimal buyPrice,
            BigDecimal sellPrice,
            long qty,
            BigDecimal pnl,
            String openEmotionTag,
            String closeEmotionTag,
            String thesis,
            String reviewNote
    ) {
    }

    public record EmotionStat(
            String tag,
            int entryCount,
            int closedCount,
            int winCount,
            BigDecimal winRatePct,
            BigDecimal totalPnl,
            BigDecimal profitLossRatio
    ) {
    }

    public record StatsResponse(
            int totalEntries,
            int taggedEntries,
            int reviewedEntries,
            int closedCount,
            BigDecimal overallWinRatePct,
            BigDecimal totalRealizedPnl,
            List<String> emotionTagOptions,
            List<EmotionStat> emotionStats,
            List<RoundTrip> losingRoundTrips,
            List<RoundTrip> recentRoundTrips
    ) {
    }

    public record SyncResult(int inserted, int skipped) {
    }

    public record DailyReport(String date, String markdown, String savedPath) {
    }
}
