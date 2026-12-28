package com.tickforge.config;

import com.tickforge.persistence.TradingRuntimeService;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 在 Spring 单例与数据源脚本初始化全部完成后启动交易运行时（恢复账本 -> 启动撮合事件消费 -> 开启行情网关）
 */
@Component
@Order(1)
public class StartupRunner implements ApplicationRunner {

    private final TradingRuntimeService runtime;
    private final com.tickforge.ws.MarketWebSocketHandler wsHandler;

    public StartupRunner(TradingRuntimeService runtime, com.tickforge.ws.MarketWebSocketHandler wsHandler) {
        this.runtime = runtime;
        this.wsHandler = wsHandler;
    }

    @Override
    public void run(ApplicationArguments args) throws Exception {
        runtime.addNotificationListener(n -> wsHandler.enqueueNotification(n.type(), n.payload()));
        runtime.start();
    }
}
