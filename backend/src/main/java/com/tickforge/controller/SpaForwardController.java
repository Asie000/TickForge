package com.tickforge.controller;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * SPA History 路由转发：仅转发前端显式声明的非根页面路径；根路径由 Spring Boot 欢迎页 index.html 自动托管。
 * 后续新增一级页面（如 /backtest /journal）在此追加即可。
 */
@Controller
public class SpaForwardController {

    @GetMapping({"/watchlist", "/terminal", "/backtest", "/journal"})
    public String forwardToIndex() {
        return "forward:/index.html";
    }
}
