package com.tickforge.controller;

import com.tickforge.quantlog.journal.DailyReviewService;
import com.tickforge.quantlog.journal.JournalModels;
import com.tickforge.quantlog.journal.JournalService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/journal")
public class JournalController {

    private final JournalService journalService;
    private final DailyReviewService dailyReviewService;

    public JournalController(JournalService journalService, DailyReviewService dailyReviewService) {
        this.journalService = journalService;
        this.dailyReviewService = dailyReviewService;
    }

    @GetMapping
    public List<JournalModels.Entry> list(@RequestParam(required = false) String symbol,
                                          @RequestParam(required = false) String emotionTag,
                                          @RequestParam(defaultValue = "300") int limit) {
        return journalService.list(symbol, emotionTag, limit);
    }

    @PostMapping
    public JournalModels.Entry create(@RequestBody JournalModels.EntryRequest req) {
        return journalService.create(req);
    }

    @PutMapping("/{id}")
    public JournalModels.Entry update(@PathVariable long id, @RequestBody JournalModels.EntryRequest req) {
        return journalService.update(id, req);
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable long id) {
        return Map.of("deleted", journalService.delete(id));
    }

    @GetMapping("/stats")
    public JournalModels.StatsResponse stats() {
        return journalService.stats();
    }

    @PostMapping("/sync")
    public JournalModels.SyncResult sync(@RequestParam(required = false) String accountId) {
        return journalService.syncSimulatedTrades(accountId);
    }

    private static final java.time.format.DateTimeFormatter STRICT_DATE_FORMATTER =
            new java.time.format.DateTimeFormatterBuilder()
                    .appendPattern("uuuu-MM-dd")
                    .toFormatter()
                    .withResolverStyle(java.time.format.ResolverStyle.STRICT);

    private static LocalDate parseDateParam(String date) {
        if (date == null || date.isBlank()) return LocalDate.now();
        try {
            return LocalDate.parse(date.trim(), STRICT_DATE_FORMATTER);
        } catch (java.time.format.DateTimeParseException e) {
            throw new IllegalArgumentException("非法日期参数 date=" + date + "，须为有效的 yyyy-MM-dd 日期");
        }
    }

    @GetMapping("/review/daily")
    public JournalModels.DailyReport previewDaily(@RequestParam(required = false) String date) {
        LocalDate d = parseDateParam(date);
        return dailyReviewService.generate(d);
    }

    @PostMapping("/review/save")
    public JournalModels.DailyReport saveDaily(@RequestParam(required = false) String date) {
        LocalDate d = parseDateParam(date);
        return dailyReviewService.generateAndSave(d);
    }

    @GetMapping("/review/export")
    public ResponseEntity<byte[]> exportDaily(@RequestParam(required = false) String date) {
        LocalDate d = parseDateParam(date);
        byte[] bytes = dailyReviewService.generate(d).markdown().getBytes(StandardCharsets.UTF_8);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"tickforge-review-" + d + ".md\"")
                .contentType(new MediaType("text", "markdown", StandardCharsets.UTF_8))
                .body(bytes);
    }
}
