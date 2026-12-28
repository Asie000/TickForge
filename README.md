# TickForge

多市场模拟交易与量化回测终端。后端 Spring Boot + Disruptor 撮合 + SQLite 持久化，前端 Vue 3 + klinecharts/ECharts，构建产物打包为**单个自包含 JAR**（内嵌前端静态资源），目标常驻内存控制在 512MB 堆 / ~300MB 工作集以内。

## 功能概览

- **看盘终端（`/terminal`）**：多周期 K 线（1m/5m/1d，MA/VOL/MACD/RSI/KDJ）、五档盘口、B/S 成交点回标、限价/市价/IOC/FOK 下单、撤单、多币种账户与持仓。
- **自选看板（`/watchlist`）**：A 股 / ETF / 港股 / 美股自选管理、实时涨跌与自选涨跌幅异动提醒（5 分钟冷却）、`MOCK` / `LIVE` 行情模式切换。
- **回测实验室（`/backtest`）**：`MA_CROSS`、`RSI_REVERSAL`、`BOLL`、`GRID` 策略；复用真实撮合/账本/市场规则；T 日信号 T+1 开盘撮合、一字板拦截、滑点、跨日 T+1 解锁；参数网格寻优（单次上限 64 组，全局并发寻优上限 2 批）与历史结果回放。
- **错题本（`/journal`）**：模拟成交同步（FIFO 回合配对、费用复用市场规则）、情绪标签归因胜率/盈亏比/亏损错题复盘、七节 Markdown 日报预览/落盘/导出（交易日 15:45 自动生成）。

## 技术架构

```
浏览器 (Vue 3 + Pinia + Axios + WS)
   │  HTTP /api/**  +  WebSocket /ws/market
   ▼
SecurityGuardFilter (Host 白名单 / Origin 白名单 / 可选 API Token)
   ▼
Controller ──► TradingRuntimeService ──► MatchingEngineService (Disruptor 单线程撮合)
   │                │                        │
   │                │                        ├─ LedgerService / OrderBook / PreTradeRiskChecker
   │                │                        └─ LedgerWalWriter (状态增量 WAL：先 force 落盘再完成 Future)
   │                ▼
   │        异步 DB 单写线程（批量 upsert orders/trade_execution/account_balance/position 与 3s 快照检查点）
   ▼
SQLite (WAL 模式)     ◄── 启动恢复：同水位检查点快照 + 重放 seq > last_wal_seq 的增量
```

关键设计：
- **确定性增量 WAL**：不依赖行情源重放指令，而是记录每次命令后的资金/持仓/冻结预约/挂单增量。重启先恢复快照水位，再重放剩余 WAL；定期原子 checkpoint 压缩 WAL。已实测 `taskkill /F` 强杀后重启账本逐分一致。
- **行情网关与做市**：`MarketGateway` 支持 `MOCK`（本地随机游走）与 `LIVE` 运行时切换；LIVE 主源腾讯、备源东财 ulist / 新浪（A 股），源级限流 + 指数退避 + `MOCK_FALLBACK` 兜底。`VirtualMarketMaker` 铺 5 档盘口（负数订单 ID，不入 `orders` 表、不计入用户委托）。
- **K 线隔离**：`ohlcv_bar.source` 区分 `HISTORY`（历史预灌/缓存，可入库）与 `REALTIME`（内存聚合实时柱，不落库），防止 MOCK 随机游走污染历史回测。
- **慢客户端隔离**：WebSocket 发送经单线程队列 + `ConcurrentWebSocketSessionDecorator`（2s 写超时 / 256KB 缓冲），单会话订阅上限 500。

## 环境要求与本地启动

- **JDK 21**（不要用 JDK 17，编译目标为 Java 21）。
- **Maven 3.9+**（推荐 3.9.x；系统自带 3.6 过旧）。
- Node 22（仅开发前端或重新打包前端时需要）。

### 方式一：运行已打包的单 JAR

```bash
# 若 frontend/dist 已存在，Maven package 会自动将其打入 JAR 的 classes/static
mvn -f backend/pom.xml clean package -DskipTests

# 从项目根目录启动（数据默认落在 ./data/）
java -jar backend/target/tickforge-backend-0.1.0-SNAPSHOT.jar
```

访问 `http://localhost:8080/`（默认只监听 `127.0.0.1:8080`）。

### 方式二：前后端分开开发

```bash
# 后端（终端 1）
mvn -f backend/pom.xml spring-boot:run

# 前端 Vite Dev Server（终端 2，代理 /api 与 /ws 到 8080）
cd frontend
npm ci
npm run dev
```

## 行情模式（MOCK / LIVE）

配置文件 `backend/src/main/resources/application.yml`：

- `tickforge.market.feed-mode`：`MOCK`（默认，周末/夜间开箱可玩）或 `LIVE`（腾讯/东财/新浪真实行情）。
- 运行时切换：
  - 前端自选看板右上角切换按钮；或
  - 调用接口 `POST /api/market/mode`，请求体 `{"mode":"LIVE"}` 或 `{"mode":"MOCK"}`。

## 安全模型与环境变量

服务带多层护栏，公网或局域网部署时请显式配置：

| 环境变量 / 配置项 | 默认值 | 说明 |
|---|---|---|
| `SERVER_ADDRESS` / `server.address` | `127.0.0.1` | 监听地址。局域网/容器访问需设为 `0.0.0.0` |
| `TICKFORGE_ALLOWED_HOSTS` / `tickforge.security.allowed-hosts` | `localhost,127.0.0.1,::1,[::1]` | 逗号分隔的允许 Host 主机名（不含端口）。**CORS、WebSocket Origin 与 Host 校验共用这一份白名单**。通过 IP 或自定义域名访问时必须加入此处；设为 `*` 放开全部（不推荐） |
| `TICKFORGE_API_TOKEN` / `tickforge.security.api-token` | 空（不启用） | API 访问令牌。启用后所有 `/api/**` 与 `/ws/**` 必须携带有效令牌 |
| `TICKFORGE_MARKET_FEEDMODE` | `MOCK` | 容器/环境变量 relaxed-binding 写法对应 `tickforge.market.feed-mode` |
| `tickforge.account.allow-manual-settle` | `false` | 手动 T+1 日结接口开关（默认关闭防绕 T+1） |
| `tickforge.account.default-id` | `default` | 默认账户 ID |
| `tickforge.db.path` | `./data/tickforge.db` | SQLite 文件路径 |

### API Token 传递方式（重要）

为防 Token 泄漏进访问日志、浏览器历史和 Referer，**后端已禁用 `?token=` 查询参数**，Token 只用常量时间比较（`MessageDigest.isEqual`）。CORS 预检 `OPTIONS` 请求不携带自定义请求头属正常浏览器行为，预检仅校验 Host/Origin 白名单并放行给 CORS 处理器，实际业务请求与 WS 握手仍强制校验 Token：

1. **HTTP API**：请求头 `X-TickForge-Token: <token>`，或 `Authorization: Bearer <token>`。
2. **WebSocket**：浏览器原生 `WebSocket` 不支持自定义请求头，改用子协议 `Sec-WebSocket-Protocol: tickforge, tf-token.<base64url(token)>` 传递。
3. **内置前端**：已完整支持 Token——
   - Axios 请求自动附带 `X-TickForge-Token`；遇到 HTTP 401 弹出一次输入框（并发 401 共享一次输入），输入后自动重试原请求并用于后续请求与 WS 重连。
   - Token 保存在 `sessionStorage`（可用 `setApiToken(token, true)` 持久化到 `localStorage`），或通过构建期环境变量 `VITE_API_TOKEN` 注入。
   - 日报 `.md` 导出改为携带 Token 请求头的 Blob 下载，不再使用 `window.open` 裸开链接。

## Docker 部署

根目录提供多阶段 `Dockerfile`（Node 22 构建前端 → Maven 3.9 + JDK 21 打单 JAR → Temurin 21 JRE 运行，内置 `HEALTHCHECK`）与 `docker-compose.yml`。

```bash
# 使用 docker compose
docker compose up -d --build

# 或手动构建运行
docker build -t tickforge:latest .
docker run -d --name tickforge \
  -p 8080:8080 \
  -e TICKFORGE_MARKET_FEEDMODE=MOCK \
  -e TICKFORGE_ALLOWED_HOSTS=localhost,127.0.0.1 \
  -e TICKFORGE_API_TOKEN=please-change-me \
  -v tickforge-data:/app/data \
  tickforge:latest
```

数据卷挂载在容器 `/app/data`（SQLite 库、WAL、归档日志、日报 `./data/reviews/`）。

## 数据库与外键说明

SQLite 连接已开启 `PRAGMA foreign_keys=ON`（见 `SqliteConfig`）。新建数据库的表包含以下外键：
- `position.symbol` / `orders.symbol` → `instrument(symbol)`（标的必须先入库，业务路径由 `ensureInstrumentRegistered` 保证）。
- `backtest_result_detail.run_id` → `backtest_run(id) ON DELETE CASCADE`。

刻意不加外键的字段：
- `trade_execution.buy_order_id / sell_order_id`：撮合对手含虚拟做市 bot 单（负数 ID），按设计不写入 `orders` 表。
- `trade_journal.trade_id / symbol`：错题本允许手动补录非本系统成交，且同步记录按 `trade_id + direction` 业务去重。

注意：SQLite 不支持给已存在的表直接 `ADD CONSTRAINT`。对升级前已建好的旧库，`CREATE TABLE IF NOT EXISTS` 会保留旧表定义，不会原地重建用户数据表。

## 常用 API

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/api/market/status` | 行情模式、数据源状态、运行时统计 |
| POST | `/api/market/mode` | `{"mode":"MOCK"\|"LIVE"}` 切换行情源 |
| GET | `/api/market/quotes` | 全部已注册标的最新行情 |
| GET | `/api/market/{symbol}/bars?interval=1d&limit=200` | K 线（`1m`/`5m`/`1d`） |
| POST | `/api/market/watchlist` | `{"symbol":"600519.SH","inWatchlist":true}` 更新自选 |
| POST | `/api/orders` | 下单（`symbol/side/orderType/price/qty`，非 MARKET 必须有正数 price） |
| POST | `/api/orders/{orderId}/cancel` | 撤单（`symbol` 可选；不传时按订单 ID 从内存跟踪器或主键查询定位） |
| GET | `/api/orders` / `/api/trades` | 订单 / 成交记录 |
| GET | `/api/account` | 账户余额、持仓与汇总 |
| POST | `/api/backtest/run` / `/api/backtest/optimize` | 运行回测 / 参数寻优（≤64 组，超限返回 400） |
| GET / POST / PUT / DELETE | `/api/journal/**` | 错题本与日报（日报 `date` 参数校验 `yyyy-MM-dd` 合法性） |
| WS | `/ws/market` | 行情（`QUOTES`）、订单（`ORDER_UPDATE`）、成交（`TRADE`）推送 |

## 测试与构建

```bash
# 后端全量测试（含撮合、WAL 恢复、端到端 HTTP+WS、回测、错题本与评审修复回归）
mvn -f backend/pom.xml test

# 前端类型检查与构建
cd frontend && npm run build
```

## 目录结构

```
backend/            Spring Boot 后端（domain / matching / market / persistence / quantlog / ws / config）
frontend/           Vue 3 + Vite 前端（src/api / components / stores / views / utils）
data/               运行期数据目录（SQLite DB/WAL、增量 WAL、日报输出；已 gitignore）
Dockerfile          三阶段单 JAR 镜像构建
docker-compose.yml  本地/服务器一键编排
```
