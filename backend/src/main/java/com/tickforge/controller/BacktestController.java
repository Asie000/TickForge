package com.tickforge.controller;

import com.tickforge.quantlog.backtest.BacktestModels;
import com.tickforge.quantlog.backtest.BacktestService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/backtest")
public class BacktestController {

    private final BacktestService backtestService;

    public BacktestController(BacktestService backtestService) {
        this.backtestService = backtestService;
    }

    @GetMapping("/strategies")
    public List<Map<String, Object>> strategies() {
        return backtestService.strategiesMetadata();
    }

    @PostMapping("/run")
    public BacktestModels.Result run(@RequestBody BacktestModels.BacktestRequest req) {
        return backtestService.runBacktest(req);
    }

    @PostMapping("/optimize")
    public List<BacktestModels.OptimizeItem> optimize(@RequestBody BacktestModels.OptimizeRequest req) {
        return backtestService.optimize(req);
    }

    @GetMapping("/data-range")
    public Map<String, Object> dataRange(@RequestParam String symbol,
                                         @RequestParam(defaultValue = "1d") String interval) {
        return backtestService.dataRange(symbol, interval);
    }

    @GetMapping("/runs")
    public List<Map<String, Object>> runs(@RequestParam(defaultValue = "20") int limit) {
        return backtestService.recentRuns(limit);
    }

    @GetMapping("/runs/{id}")
    public BacktestModels.Result detail(@PathVariable long id) {
        return backtestService.runDetail(id);
    }

    @DeleteMapping("/runs/{id}")
    public Map<String, Object> delete(@PathVariable long id) {
        return backtestService.deleteRun(id);
    }
}
