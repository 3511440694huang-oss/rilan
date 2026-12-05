# 日览 · 天气同步慢（长时间 loading）成因与优化调研

- **调研对象**：`app.rilan.daily`（Kotlin + Jetpack Compose，本地日报 App）的天气链路
- **症状**：部分机型 / 网络下，天气卡片长时间 loading 或很久才出
- **调研日期**：2026-11-27
- **代码基线**：`app/src/main/java/app/rilan/daily/data/WeatherClient.kt`、`data/Http.kt`（只读，未改动）
- **方法**：官方文档 / RFC / AOSP 源码与提交 / 运维与排障文献 / 他项目踩坑笔记 + 本机实测

> **实测环境说明（重要）**：下文所有 curl 实测均在本机（Android/Termux）经 `127.0.0.1:7890` Clash 代理发出，**不等于国内蜂窝网络的真实路径**。因此：
> - **体积类数据**（payload / gzip 比）可信、可直接采信；
> - **耗时类数据**只作"量级参照"，不要当成国内实测延迟结论。
>
> 复现命令见文末附录。

---

## ① 结论摘要

1. 卡顿的主因**不是数据量、也不是 GZIP**（全量预报 gzip 后仅 **1.5 KB**），而是**连接建立与"串行等失败"的时间预算**：单个源在坏网络下可能先后吃掉"多地址 × 4.5s 连接超时 × 2 次重试"。
2. `HttpURLConnection` 的 `connectTimeout` **不覆盖 DNS、且对每个 IP 各计一次**；Android 内置 OkHttp 长期停在 2.7.x，**没有 Happy Eyeballs**。IPv6 AAAA 可达性差的网络（很常见的"半残双栈"）会白等数秒——这正是"部分机型/部分网络"的最佳解释。
3. 现有兜底顺序把**最慢/最不靠得住的源放在第一顺位**：Open-Meteo（纯海外）→ wttr.in（**39 KB 不压缩**、全球性宕机史）→ met.no（**UA 违规可被判 403**）。三个源全在境外，没有一条"国内直连"路径。
4. `wttr.in ?format=j1` 实测 **39,144 B 且服务端不做 gzip**；配 5s readTimeout，弱网下基本是"必超时"，等于给链条多塞一段纯等待。
5. `api.met.no` 明确要求 UA 携带 App 名+联系方式，且**"冒充浏览器 UA"本身就是违反 ToS**（官方 FAQ 原文）；当前 `Http.kt` 统一使用伪造 Chrome UA，这个源随时可能整条失效。
6. 最有效的三件事都**不依赖换源**：①先渲染缓存再刷新（现在**没有天气磁盘快照**，冷启动只能干等）；②短连接超时 + 并行竞速（对冲），给整条链一个 5~8s 硬预算；③按当前网络做一次"源测速"，动态决定先打哪个源。
7. 若长期要稳，建议加一个**国内免 Key 源**：`www.nmc.cn/rest/weather?stationid=…`（实测 11.3 KB / 0.7s，一次给全 7 天预报 + 实况 + AQI + 预警）；代价是需要一份 城市名→stationid 映射。
8. 反直觉但重要：**限制重试次数比调大超时更有效**。当前"主源失败重试 1 次"在最坏路径上等于把 4.5s 的等待翻倍，而它换来的成功率远不如"立刻换源"。

---

## ② 根因清单（按可能性排序）

### R1. 冷连接建立成本 + 多地址串行尝试（可能性：★★★★★）

**机理**
- 一次 HTTPS 请求的耗时序列是：`DNS → 路由尝试 → TCP → TLS → 请求 → 响应头 → 响应体`。缓存命中或连接复用才会跳过前几段。
- `OkHttp` / Android `HttpURLConnection` 的 `connectTimeout` **只约束"新 TCP socket 连接"这一段**，DNS 解析、以及完整调用耗时都在它之外；要兜住全过程得用 `callTimeout`，而 **`HttpURLConnection` 没有暴露 `callTimeout` 这一层**。
- 解析出多个地址（`AAAA` + `A`）时，客户端是**逐个地址串行尝试**，**每个地址各消耗一次 `connectTimeout`**。
- 本项目主源 `CONNECT_TIMEOUT_MS = 4500` + `REQUEST_RETRIES = 1`，于是最坏：
  `2 个地址 × 4.5s × 2 次尝试 ≈ 18s`，还没算 TLS 和读。

**判断依据（证据强）**
- Android 网络栈文献明确写：`connectTimeout` "只约束新 TCP socket 的连接阶段，DNS 和完整调用在它之外"；且"取消也不保证底层同步 DNS 等不可中断阶段立即返回" —— [Gracker/android-internals-wiki · 12.1](https://github.com/Gracker/android-internals-wiki/blob/master/src/part2-performance/ch12-apk-network/01-android-network-tls-performance.md)
- 工程侧复现过同一算术："当 DNS 解析返回多个服务端 IP 时，OkHttp 会逐个尝试每个 IP 建立 TCP 连接，每个 IP 的连接尝试都会单独占用一次你配置的 connectTimeout……解析到 2 个 IP、配置了 5 秒连接超时、重试 2 次，总耗时就能轻松突破 30 秒" —— [火山引擎技术文章](https://www.volcengine.com/article/4197865)
- 本机实测（经代理，量级参照）：`api.open-meteo.com` 首次 `TLS 握手 3.94s`、`TTFB 4.20s`；连接复用后同样的全量请求只要 `1.45s`。**说明冷连接成本远大于传输成本。**

**怎么验证（不改码也能做）**
```bash
# 手机上（Termux）跑，看时间花在哪一段
curl -o /dev/null -w "dns=%{time_namelookup} tcp=%{time_connect} tls=%{time_appconnect} ttfb=%{time_starttransfer}\n" \
  "https://api.open-meteo.com/v1/forecast?latitude=39.9042&longitude=116.4074&current=temperature_2m"
# 分别试 IPv4 / IPv6，差异明显就是 R1
curl -4 -o /dev/null -w "v4 ttfb=%{time_starttransfer}\n" "$URL"
curl -6 -o /dev/null -w "v6 ttfb=%{time_starttransfer}\n" "$URL"
```
若同一 URL 时快时慢、`v6` 明显慢或超时而 `v4` 正常，即为 R1。

---

### R2. 串行 `trySources` 没有总预算，也没有"先出旧数据"的逃生口（可能性：★★★★★）

**机理**
- `trySources` 是**严格串行**、且切换条件是"前一个**失败**"，不是"前一个**慢**"。所以只要主源不报错、只是慢，用户就一直盯 loading。
- 主源 4.5/9s + 重试，备用源 3/5s 不重试：`4.5+9 + 4.5+9 + 3+5 + 3+5 ≈ 43s` 理论最坏（task 描述里的"20s+"已经算保守）。
- **有磁盘缓存，但只有"有旧数据"时才救命**：`Prefs.saveWeatherCache` / `loadWeatherCache`（`JsonCodec.encode/decodeWeather`）确实把 `WeatherData` 落盘了，`bootstrap → buildInitialHome` 也会读；但 `buildInitialHome` 对自动定位有一道 `lastLocationAt > 0L` 的门槛，且无缓存（新装 / 换城市 / 清数据 / 从未定位成功）时没有任何占位，只能同步等网络。**真正缺的是"无缓存时先出温度"和"有缓存时明确标更新中"，而不是从零加缓存层。**（本节初稿写成"没有天气磁盘快照"，已按代码核对更正。）

**判断依据（证据强）**
- 代码：`trySources()` 串行 `for`；`isWeatherStale()` 只看时间戳；`refreshWeatherInternal()` 直接 `beginRefresh()` 置 loading。
- 这是业界公认的反模式：缓存可以"立刻返回 stale 内容、后台再校验"，即 `stale-while-revalidate`，目的就是"隐藏延迟" —— [RFC 5861](https://datatracker.ietf.org/doc/html/rfc5861)、[web.dev](https://web.dev/articles/stale-while-revalidate)。

**怎么验证**
看用户反馈的时间分布：如果"慢"集中在 **冷启动 / 隔很久打开 / 切网络后第一次**，而非每次轮询都慢 → R2 成立。

---

### R3. wttr.in 作为第二兜底：39 KB 不压缩 + 全球性不稳定（可能性：★★★★☆）

**实测（体积可信）**
| 源 | HTTP | 传输体积（原样） | gzip 后 | 说明 |
|---|---|---|---|---|
| `wttr.in/…?format=j1` | 200 (HTTP/2) | **39,144 B** | **39,144 B（服务端不压缩）** | `cache-control: max-age=600`，`content-type: text/plain` |
| Open-Meteo 全量 URL | 200 (HTTP/1.1) | 6,983 B | **1,554 B**（≈4.5×） | 带 `X-RateLimit-Limit: 600/min` |
| `api.met.no/…/compact` | 200 (nginx) | 39,922 B | **2,780 B**（≈14×） | `Expires` 约 30 分钟后 |
| `www.nmc.cn/rest/weather` | 200 | 11,293 B | 2,414 B（服务端未压缩） | 一次给 7 天预报 + 实况 + AQI |

- wttr.in 的 `j1` 是"全字段 3 天逐时 + 天文 + 邻近站"的巨型 JSON。它**不接受 gzip**，所以这 39 KB 是实打实要传的。
- 配 `FAST_READ_TIMEOUT_MS = 5000`：弱网（比如 6–8 KB/s）下 39 KB 需要 5–6.5s，**卡在超时边界**，大概率超时 → 白白多等 3s 连接 + 5s 读，然后才轮到 met.no。

**服务可用性证据（中等）**
- 2025-02：`Failed to connect to wttr.in port 80 after 21162 ms` —— [chubin/wttr.in#1068](https://github.com/chubin/wttr.in/issues/1068)
- 2025-06：站点"down 了大概一周" —— [chubin/wttr.in#1092](https://github.com/chubin/wttr.in/issues/1092)
- 中文生态里做中国天气的实践者，直接把 wttr.in / Open-Meteo 列为"避免使用"的境外源 —— [moji-weather skill](https://ottermind.ai/zh-CN/skills/moji-weather)

**注意**：目前**没有**wttr.in 被墙的直接证据；能确认的是"单点境外服务 + 不压缩 + 有宕机史"。把它当第二兜底，性价比很低。

---

### R4. Open-Meteo 在境外、且按 IP 限流（可能性：★★★☆☆）

**机理 / 依据**
- 纯海外服务器，国内访问"易超时、高峰期频繁 429、长时间连接失败"，延迟通常 200–500ms、高峰 1s+ —— [2026 免费天气 API 实测对比](http://mp.weixin.qq.com/s?__biz=MzkzMzc4NTkxOA==&mid=2247484273&idx=1&sn=cabda689a0685bfae7638e8b399a7fb2)
- 免费额度：**每分钟 600 / 每小时 5000 / 每天 10000，超了不预警、直接封 IP**；且**额度按主机名分桶**——`historical-forecast-api.open-meteo.com/v1/forecast` 的参数与返回结构与主站完全一致，可做免费备份主机 —— [weather-fighter 实现笔记](https://github.com/lolikonnn/weather-fighter/blob/main/docs/NOTES.md)
- 本机实测主站响应头确实带 `X-RateLimit-Limit: 600.0`（每分钟），与上述数字一致。
- 另有项目明确记录"open-meteo 在中国境内难以访问" —— [zread 地理编码回退报告](https://zread.ai/mekos2772/ios-location-spoofer/21-geocode-and-elevation-fallbacks)

**含义**：换主机只解决 429，**不解决延迟**（同一海外路径）。不要把它当成"加源"方案。

---

### R5. met.no 的 User-Agent 不合规 → 可能整条 403（可能性：★★★☆☆，但**后果严重**）

**机理**
- 当前 `Http.kt` 对所有请求统一发送**伪造的 Chrome UA**。对多数站点无妨，但对 `api.met.no` 是**明确的 ToS 违规**。

**判断依据（证据强，官方原文）**
- "Newer services like **Locationforecast/2.0** have stricter rules and will **block instead of throttle** if the User-Agent is missing or **generic**." —— [MET Norway FAQ](https://api.met.no/doc/FAQ)
- 403 的另一成因写得更直白：被拉黑的原因包括 **"by pretending to be another website or client"**；并明确 **"trying to mimic browser User-Agent headers is in violation of the TOS which can lead to blocking"** —— 同上
- ToS 要求 UA 含 **App 名+版本 + 联系方式**（邮箱 / 可提 issue 的仓库），示例：`MyTestApp/0.1 support@example.com` —— [MET Norway Terms of Service](https://docs.api.met.no/doc/TermsOfService)
- 另外：met.no **只支持 HTTPS**（v3 起），"如果检测到每次 HTTPS 前都有一次 HTTP 调用，很可能被封"；**支持 gzip**；限流 20 req/s。

**含义**：它是最末兜底，一旦 403，前面两个源都失败时用户就是"彻底没有天气"。修法极便宜（见 ④-P0-4）。

---

### R6. DNS 才是真正的"不可控段"：污染 / 私有 DNS / 双栈（可能性：★★★☆☆）

**机理**
- `HttpURLConnection` 的同步 `InetAddress` 解析**不可中断、无超时**；取消也不保证立即返回。
- 国内解析境外域名常见被污染 / 劫持到错误 IP → TCP 直接挂在 SYN 阶段，直到 `connectTimeout`。
- Android 9+ 的**私有 DNS（DoT）**：DoT 服务器不可达/被干扰时，首次查询会挂；AOSP 侧的 DoT 重校验逻辑里还带"传输标记不可用后至少 5 分钟内不再使用"的状态机 —— [DnsResolver 提交记录](https://gitlab.e.foundation/e/os/android_packages_modules_DnsResolver/-/commits/8823d35cc7efb70e017edba0c73a448f9128220e)
- 双栈"半残"网络（有 AAAA 但 IPv6 不通）是移动端的经典坑：选 IPv6 后要**30–75 秒**才回退（无 Happy Eyeballs 时） —— [IO::Socket::HappyEyeballs](https://web.do.metacpan.org/release/GETTY/IO-Socket-HappyEyeballs-0.001/view/README.md)；Android 上同类现象被反复记录，如 Jelly Bean 时代"IPv6 回退接近一分钟" —— [StackOverflow](https://stackoverflow.com/questions/17305974/forcing-httpurlconnection-to-ipv4-only)

**判断依据（针对本项目）**
- Android 的 `HttpURLConnection` 自 4.4 起是 OkHttp 的分叉实现，AOSP 内置版本长期停在 **OkHttp 2.7.x** 一线 —— [SO 汇总](https://stackoverflow.com/questions/54999057/is-okhttp-part-of-android-or-not)
- 而 **Happy Eyeballs / Fast Fallback 是 OkHttp 5.x 才默认开启**（OkHttp 5.4.0 起默认启用，固定源码每隔 **250 ms** 启动候选 TCP 建连，先成功者胜出）—— [Gracker · 24.5](https://github.com/Gracker/android-internals-wiki/blob/master/src/part5-app/ch24-io-network/05-mobile-network-connection-resilience.md)
- 结论：**本项目的 `HttpURLConnection` 路径上没有 Happy Eyeballs**，双栈坏掉就只能是串行等到超时。这正是"部分机型/部分网络"的机制性解释。

**怎么验证**
```bash
adb shell settings get global private_dns_mode      # hostname / opportunistic / off
adb shell dumpsys connectivity | grep -i -A3 "LinkAddresses\|DnsAddresses"
# 手机侧对照：
curl -4 -o /dev/null -w "v4=%{time_connect}\n" https://api.open-meteo.com/ ; \
curl -6 -o /dev/null -w "v6=%{time_connect}\n" https://api.open-meteo.com/
```

---

### R7. 代理 / VPN / ROM 网络助手 / 省电策略（可能性：★★☆☆☆）

- 部分国产 ROM 的"安全中心/网络助手"会接管 App 流量做过滤；系统级 VPN、Clash 类工具、企业 MDM 代理也会给每个新连接加握手开销。
- 判据：只在特定机器复现、且该机装了代理/VPN；用 `adb shell dumpsys connectivity | grep -i vpn` 或对比飞行模式前后。

---

### R8. 连接池复用"看起来做了，但冷启动时没有东西可复用"（可能性：★★★☆☆）

- `Http.requestRaw` 成功时不 `disconnect()`、把连接还给池子，**这个做法是对的**（本机实测复用后 1.45s vs 冷连 4.2s，差距就在这）。
- 但池子是按 **host** 复用的：主源、wttr、met.no 是三个不同 host，兜底切换**不可能**复用，每次换源都是全新 TLS。
- 冷启动/杀进程后第一次刷新，**必然**是三次冷连（若走到兜底）。`disconnect()` 出现在失败路径，会主动丢弃连接，属于预期行为。
- **真正缺的是"数据级缓存"，不是"连接级缓存"**（见 R2）。

---

### R9. 载荷与参数（结论：**不是瓶颈，别在这上面花力气**）

实测：全量预报（`hourly` 3 变量 + `daily` 7 天 + `past_days=1`）**原始 6,983 B / gzip 1,554 B**。
即使把 `hourly` 全砍掉，也就省 1 KB 左右——**在 4.5s 的连接超时面前没有意义**。
`LocationClient` 最多 8s 且与天气并行，不构成瓶颈（`refreshWeatherInternal` 里 `early = async { … }` 确实是先起天气）。

---

### 已排除 / 澄清

| 疑点 | 结论 | 依据 |
|---|---|---|
| **GZIP 没开？** | **已开，且实现正确** | `Http.kt:130` 显式 `Accept-Encoding: gzip`，`:154-157` 用 `GZIPInputStream` 解压 |
| 手动设 gzip 会不会坏掉透明解压？ | 会——但本项目自己解了，正确 | Android 的透明 gzip 只在"请求头里没有 `Accept-Encoding`"时由框架接管（`if (requestHeader.get("Accept-Encoding") == null) transparentGzip = true`）—— [AOSP libcore 提交](https://android.googlesource.com/platform/libcore.git/+/50ae32218918eae80298bd1ab8e4f588bbbabdb2%5E%21/)；官方说明见 [Android's HTTP Clients](https://android-developers.googleblog.com/2011/09/androids-http-clients.html) |
| 传输体积大导致慢？ | 否。主源 gzip 后 1.5 KB | 本机实测 |
| 定位拖累天气？ | 否，已是并行的 `async` | `AppRepository.refreshWeatherInternal` |
| `wttr.in` 会被浏览器 UA 影响？ | 是隐患（wttr 对浏览器 UA 走 HTML），但本项目用的是 `format=j1`，返回 JSON，无碍 | 本机实测 `content-type: text/plain` + JSON 正文 |

---

## ③ 候选优化方案表

> 收益按"用户可感知的 loading 时长"估算；成本按"1 人日"为粒度。
> 行内 `P0/P1/P2` 对应 ④ 的落地批次。

| # | 方案 | 预期收益 | 实现成本 | 风险 |
|---|---|---|---|---|
| **A** | **缓存优先渲染（stale-while-revalidate）**：`WeatherData` 落盘，启动即有内容，后台刷新，角标显示"更新于 HH:mm" | ★★★★★ 冷启动感知从 4~20s 降到 **0ms** | P0，~0.5 人日（`JsonCodec` 已有序列化范式，直接扩） | 低。需处理"城市切换后旧数据串味"（缓存 key 带 lat/lon 或 city） |
| **B** | **收紧超时 + 砍重试**：connect 4500→**1800ms**，read 9000→**3500ms**，重试 1→**0**（改为换源） | ★★★★ 最坏等待从 ~43s 压到 ~10s | P0，改 4 个常量，**5 分钟** | 低。弱网下主源成功率略降 → 由 C 的并行竞速补回 |
| **C** | **对冲 / 并行竞速**：主源发出后 **700~900ms** 未响应就并行发第二源，首个成功即取消其余 | ★★★★ p99 明显下降（业界同类做法 p99 降幅可达 74%） | P0，~0.5 人日（`coroutineScope` + `select`/`awaitAny`） | 中。请求数翻倍 → 注意 Open-Meteo 600/min 限额；只在"用户可见的首屏刷新"对冲，轮询不对冲 |
| **D** | **按当前网络测源速、动态排序**：启动/切网时用 1.2s 超时各探一次，把最快源记进内存（当日有效） | ★★★★ 直接命中"部分机型/网络"的差异 | P1，~0.5 人日 | 中。探测本身耗流量（可只探 HEAD 或最小参数）；结果要按网络变化失效 |
| **E** | **加国内免 Key 源 `www.nmc.cn`**：一次拿 7 天预报 + 实况 + AQI + 预警 | ★★★★ 国内直连（实测 11.3 KB / 0.7s），彻底绕开境外链路 | P1，~1.5 人日（需 `城市名→stationid` 映射；`CityResult` 目前只有 name/admin/lat/lon） | 中。非官方接口、无文档无 SLA、**9999 哨兵**必须过滤；UA 需像桌面浏览器 |
| **F** | **加 `d1.weather.com.cn`（中国天气网）** | ★★★ 极快、极小（`sk_2d` 仅 382 B） | P1，~1 人日 | **中高**：强制校验 `Referer: https://www.weather.com.cn/`（本机实测无 Referer 直接 **403**）；返回是 `var dataSK={…}` 的 JS 变量，要剥壳；城市 ID 是另一套 `101xxxxxx` |
| **G** | **换/引入 OkHttp 5.x 替换 `HttpURLConnection`** | ★★★★ 直接获得 `callTimeout`（兜住 DNS）、`fastFallback`（Happy Eyeballs）、`Dns` 覆写（强制 IPv4）、`EventListener` 埋点 | P2，~1.5 人日 + 依赖 | 中高。**与项目"不引第三方库、减少包体和构建风险"的既定约定冲突**（`Http.kt:22` 原话） |
| **H** | **自建 Cloudflare Worker 反代 Open-Meteo**（或 GitHub Actions 每 30 分钟产静态快照） | ★★★★ 国内直连 + 保留原有数据结构，几乎不用改解析 | P1，~0.5 人日（一次性部署） | 中。多一个自己维护的外部依赖；CF 免费版走 HK/SG，需要实测 |
| **I** | **降级 wttr.in 顺位 / 直接移除** | ★★★ 少一段 39 KB 的必然等待 | P0，改一行 | 低 |
| **J** | **修 met.no 的 UA**（`headers` 覆盖 UA，`Http.kt` 已支持后写覆盖） | ★★★ 保住最后一道兜底 | P0，**5 分钟** | 极低 |
| **K** | **失败负缓存**：某源失败后 60s 内不再试；成功 TTL 与节流周期对齐 | ★★ 减少无效重打 | P0，~0.2 人日 | 低。TTL 写错会把成功后的重试也锁死（有前车之鉴） |
| **L** | **请求去重（inflight 合并）**：同一 URL 并发只保留一个 in-flight | ★★ 避免 `full` 与 `fast` 两条流互相打同一接口 | P1，~0.2 人日 | 低 |
| **M** | **DNS/连接预热**：Application 启动即发一个最小请求把 TLS 建好 | ★★ 首次刷新少 1–1.5s | P1，~0.2 人日 | 低。别在冷启动抢占首屏 I/O |
| **N** | **超时兜底 UI**：loading 超过 3s 就显示上次数据 + "正在更新"；失败显示"离线数据" | ★★★ 感知改善，比真提速更稳 | P0，~0.3 人日 | 低 |
| **O** | **IPv4 优先**（自定义 `Dns` 或先解析 IPv4 再连） | ★★★ 直接消掉 R6 | 仅 G 可行；不改库做不干净 | 高。硬编 IPv4 与"IPv6-only 网络"冲突（IPv6-only 运营商已存在） |
| **P** | **载荷瘦身**（砍 hourly / past_days） | ☆ 收益 ~1 KB | 低 | **不建议**：投入产出比接近 0 |

---

## ④ 推荐落地方案

### 0. 目标与预算

| 指标 | 现状 | 目标 |
|---|---|---|
| 冷启动首屏出天气 | 4~20s+ | **≤ 100ms**（缓存直出） |
| 无缓存时首屏出天气 | 不定 | **≤ 3s**（P50）/ **≤ 8s**（硬预算） |
| 最坏链路总耗时 | ~43s（理论） | **8s 强制截止** |
| 兜底源里"国内可直连"的数量 | 0 | ≥ 1 |

**总预算原则**：从发起刷新开始计时，**8s 后无论结果如何都必须结束 loading**（有旧数据就显示旧数据 + "更新失败"）。

---

### P0（当天可做，零外部依赖，收益最大）

#### P0-1 先出缓存，再刷新（方案 A + N）

- 把 `WeatherData` 序列化落盘（`WeatherData` / `DailyWeather` / `HourlyWeather` 都是纯数据类，`JsonCodec.kt` 已有 `AppSettings` 的范式可抄），文件名带坐标前缀：`weather_<lat>_<lon>.json`。
- 刷新流程改为：`读缓存 → 立即渲染（带 updatedAt）→ 后台刷新 → 成功则覆盖并更新 UI`。
- 三档 TTL（建议值）：

| 档位 | 时长 | 行为 |
|---|---|---|
| 新鲜 | **10 min**（沿用现有 `WEATHER_FULL_TTL_MS`） | 直接渲染，不请求 |
| 陈旧 | 10 min ~ **24 h** | **先渲染**，同时后台刷新；UI 标"更新于 HH:mm" |
| 过期 | > 24 h | 渲染但标灰 + "离线数据"，强制刷新 |

- 失败时**保留旧数据**并标注状态，不要清空卡片（现在的行为是失败即空 → 用户看到的就是"一直 loading"或"没有天气"）。

预期：冷启动感知从"数秒白屏"变"立刻有数"。

#### P0-2 收紧超时、砍掉主源重试（方案 B）

| 参数 | 现值 | 建议值 | 理由 |
|---|---|---|---|
| `CONNECT_TIMEOUT_MS` | 4500 | **1800** | 每个 IP 各计一次；2 个地址 = 3.6s，可接受 |
| `READ_TIMEOUT_MS` | 9000 | **3500** | 全量响应 gzip 仅 1.5 KB，3.5s 足够覆盖弱网 |
| `REQUEST_RETRIES` | 1 | **0** | 重试=再付一次 DNS+握手；"换源"比"重试"便宜 |
| `RETRY_DELAY_MS` | 350 | — | 随之失效 |
| `FAST_CONNECT_TIMEOUT_MS` | 3000 | **1200** | 兜底源本就该"快试快换" |
| `FAST_READ_TIMEOUT_MS` | 5000 | **2500** | 配合 wttr 降级 |
| **新增**：整条链硬预算 | 无 | **8000ms**（`withTimeout` 包住 `trySources`） | 兜住 DNS 等不可中断段 |

> 注：`connectTimeout` 兜不住"DNS 卡住"，所以**必须**再加一层 `withTimeout` 作为总闸（`Http.getText` 是 `suspend`，`withTimeout` 能取消协程；底层 socket 可能要等下个检查点才真正释放，但**用户侧的 loading 会准点结束**——这正是我们要的）。

#### P0-3 对冲 / 并行竞速（方案 C）

```
发出主源
  ├─ 700~900ms 内没拿到响应头 → 并行发出第二源
  ├─ 仍无结果，1800ms → 并行发出第三源（若有）
  └─ 任一成功 → 立即取消其余，采用最快者的数据
```

- **对冲延迟取 700~900ms**：参考 RFC 8305 的 250ms 是"同一域名的双栈竞速"（LAN/城域网量级），跨洲天气 API 的 p50 在 0.5~1.5s，取 250ms 会过度对冲。**800ms 是个稳妥起点**，可按"最近 20 次首包时间的中位数 × 1.2"自适应。
- **谁可以不对冲**：后台 `fastWeatherJob` 轮询（用户看不见），避免无谓翻倍。
- **配额**：Open-Meteo 600 次/分钟/IP，一个用户对冲一次最多 2 次请求，完全无压力；但仍建议失败后 60s 内不再重打（方案 K）。
- 实现要点：`coroutineScope { launch{}; launch{} }` + `awaitAny`，取消用 `coroutineScope` 结构化并发；**注意 `CancellationException` 必须原样向上抛**（现有 `trySources` 已有这个纪律，别写丢）。

#### P0-4 修 met.no 的 UA（方案 J，5 分钟）

`Http.requestRaw` 里 `headers.forEach { setRequestProperty(k, v) }` **在 UA 之后执行**，所以调用方可以直接覆盖，不用动 `Http.kt`：

```kotlin
// 只对 met.no 这一路生效
headers = mapOf(
    "User-Agent" to "RilanDaily/1.x (app.rilan.daily; +https://<你的仓库或主页>)"
)
```

要点（照抄 met.no ToS 要求）：
- 格式：**`AppName/version` + 联系方式**（邮箱优先；或用"可提 issue 的仓库链接"，官方明确接受）；
- **不要**写成浏览器 UA（官方点名"冒充浏览器"属违规，可导致封禁）；
- **不要**用 `Dalvik/2.1.0`、`wget/1.12` 这类泛化 UA（官方 FAQ 点名会 429/403）。

#### P0-5 wttr.in 降级（方案 I）

- 先把它从第 2 顺位降到**最后**，或直接从 `sources` 里移除。
- 理由：39 KB 不压缩 + 5s 读超时 = 弱网必超时；且它的数据粒度（3 天）本来就弱于 met.no。
- 如果只想"少改"，最小动作是：**保持顺序但把 `FAST_READ_TIMEOUT_MS` 提到能覆盖 39 KB 的值（≥8000ms）反而更糟**——所以正确方向是降级而不是调大。

#### P0-6 失败负缓存（方案 K）

- 某源失败后 60s 内不再尝试；成功时 TTL 与轮询周期对齐。
- 前车之鉴（同项目笔记里的原话）：把"下次允许拉的时刻"写成"不管成败都推进"，会出现"一次失败锁死半小时"。**失败只推 60s，成功才推满 TTL。**

---

### P1（一周内，体系性改善）

#### P1-1 加一个国内免 Key 源（方案 E）——**推荐首选 nmc.cn**

实测（本机经代理）：

```
GET https://www.nmc.cn/rest/weather?stationid=Wqsps     # Wqsps = 北京
200 · 11,293 B · 0.70s · 一次返回 7 天预报 + 实况 + AQI + 预警
```

关键细节（**踩坑点，必须按这个来**）：
1. `stationid` **不是** 5 位 WMO 站号：`54511`（北京观测站）会返回 `{"msg":"success","code":0,"data":""}`——**HTTP 200 但 data 是空的**，只看状态码永远发现不了。必须用 `/rest/province/{省码}` 返回的 `code`（形如 `Wqsps`）—— [nmc.cn 接口参考](https://git.nite07.com/nite/skills/src/branch/main/china-weather-query/references/nmc-api.md)。
2. 需带**桌面浏览器 UA**（"requests without it may be refused"）。
3. **9999 是哨兵值，不是数值**：本机抓到的北京实况里 `airpressure: 9999.0`、`img: "9999"` 同时出现；`predict.detail[0].day` 里的 `temperature` 也常是 `"9999"`（当日白昼已过）。必须**按值过滤**，不能按城市白名单。
4. 城市名→stationid：可内置一份映射（约 2500 个条目，压缩后很小），或首次用 `province/all → province/{code}` 两次请求按名字解析并缓存。
5. 重名城市存在（如"朝阳"北京/辽宁），需要省名消歧 —— 正好 `CityResult.admin` 字段有省份信息可用。

备选（按推荐度）：
- **和风天气**：国内直连、稳定、文档全、**2025-03 起每月 5 万次免费**（[官方公告](https://blog.qweather.com/post/update-pricing-253/)），但**需要 Key**（APK 内嵌有泄露风险，个人自用可接受）。
- **彩云天气**：免费版对学生/爱好者开放、10000 次额度、QPS 1（[价目表](http://www.caiyunai.com/api/weather_intro.html)），同样**需要 token**。
- **`d1.weather.com.cn`**：最小（`sk_2d` 仅 382 B）、最快，但**必须带 `Referer: https://www.weather.com.cn/`**（本机实测无 Referer → **403**），且返回 `var dataSK={…}` 需剥壳 —— [实现示例](https://2libra.com/post/sharing-discoveries/0xxf2L7)。

#### P1-2 按网络测源速、动态排序（方案 D）

- 触发时机：App 启动后首次刷新、网络类型变化（WiFi↔蜂窝）、上次成功率低。
- 做法：给所有源发**最小参数**请求（如 `current=temperature_2m` 单变量），并发、各 1200ms 截止；**先返回者胜**，结果存内存并记 `networkId`。
- 效果：把"固定顺序"换成"当前网络下最快的那个先上"，正面对症"部分机型/网络"。
- 成本 ~0.5 人日，风险可控（失败就回落到默认顺序）。

#### P1-3 自建反代（方案 H，可选但很值）

- 一个 20 行的 Cloudflare Worker：`GET /forecast?... → 转发 api.open-meteo.com`，响应头加 `Cache-Control: max-age=600`。
- 好处：国内→CF 边缘通常比国内→欧洲源快得多；**上层数据结构一行不用改**；还能顺便躲掉按 IP 的 429。
- 备选：GitHub Actions 每 30 分钟为热门城市预生成静态 JSON，客户端读 CDN（同项目笔记里有成熟做法）。
- 风险：多一个需要自己维护的外部点；**上线前先在国内蜂窝实测**再决定是否放进主链路。

#### P1-4 请求去重（方案 L）

- `weatherJob` / `fastWeatherJob` 两条流可能打同一 URL。加一个 `inflight: Map<String, Deferred<…>>`，同 key 复用。
- 附带好处：失败也进 inflight 表 60s，天然实现 P0-6。

---

### P2（可选，需权衡）

#### P2-1 换 OkHttp 5.x（方案 G）

**能拿到什么**：`callTimeout`（真正兜住 DNS + 全程）、`fastFallback`（Happy Eyeballs，250ms 竞速）、`Dns` 覆写（可控 IPv4 优先）、`EventListener`（vDNS/TCP/TLS/读 分段埋点，**排障神器**）、`connectionSpecs`。

**代价**：与 `Http.kt:22` 的既定原则（"不引第三方库，减少包体和构建风险"）冲突；APK 体积增加数百 KB；OkHttp 5 要求 Kotlin/AGP 版本匹配，需要验构建。

**折中**：只在 `WeatherClient` 的天气链路上引入 OkHttp（其他十几路 RSS 保持 `Http`），但两套栈并存又会各自建连接池——需评估。**建议：先做完 P0 + P1-1，再决定要不要付这个成本。**

#### P2-2 IPv4 优先（方案 O）

- 能显著消掉"半残双栈"问题，但对**IPv6-only 网络**是致命的（部分运营商已纯 v6）。若做，必须是"可回退"的：先试 v4，失败再 v6，而不是硬禁 v6。
- 更稳的等价物：等 OkHttp 5 的 `fastFallback`（两者都试，先到先得），而不是自己禁掉一族。

#### P2-3 不建议做

- **载荷瘦身**（砍 `hourly` / `past_days`）：gzip 后本来只有 1.5 KB，省不出任何体感。
- **把 wttr.in 超时调大到 10s**：方向反了，会让弱网更慢。

---

### 推荐的最终源顺序与超时（合并后）

| 顺序 | 源 | 定位 | connect | read | 备注 |
|---|---|---|---|---|---|
| 1 | Open-Meteo（或其自建反代） | 主源 | 1800ms | 3500ms | 有反代则国内直连 |
| 2 | **nmc.cn**（或和风/彩云） | **国内兜底** | 1500ms | 3000ms | 免 Key；过滤 9999 |
| 3 | met.no | 海外兜底 | 1500ms | 3000ms | **必须修 UA** |
| — （移除或最后） | wttr.in | 不建议保留 | — | — | 39 KB 不压缩 |

对冲：主源 **800ms** 未响应 → 并行发 2 号；**1800ms** → 并行发 3 号；首个成功即取消其余。
总闸：**8s** `withTimeout`，到点即结束 loading 并显示缓存/错误。

---

### 落地顺序建议

```
第 1 批（0.5 天，零风险）：P0-1 缓存直出 → P0-2 超时/重试 → P0-4 UA → P0-5 wttr 降级 → P0-6 负缓存
第 2 批（0.5 天）：P0-3 对冲 + 8s 总闸 + P0 的 UI 兜底
第 3 批（1~2 天）：P1-1 加 nmc.cn → P1-2 测源速 → P1-4 去重
第 4 批（可选）：P1-3 反代 / P2-1 OkHttp
```

**验收**：在"弱网 + 双栈半残"模拟下（Android 模拟器限速 64 kbps + 打黑洞的 IPv6 路由），测量 `冷启动首屏出天气`、`P50/P95 出天气`、`兜底成功率`三项，落盘到埋点里长期观察。

---

## ⑤ 参考链接

### 数据源可用性

1. [2026 免费天气 API 实测对比（Open-Meteo 国内劣势：纯海外、易超时、高峰 429）](http://mp.weixin.qq.com/s?__biz=MzkzMzc4NTkxOA==&mid=2247484273&idx=1&sn=cabda689a0685bfae7638e8b399a7fb2)
2. [weather-fighter 实现笔记：Open-Meteo 额度按主机分桶、429 表现、`historical-forecast-api` 可作备份、气象局 9999 哨兵、d1 需 Referer、cma 406](https://github.com/lolikonnn/weather-fighter/blob/main/docs/NOTES.md)
3. [zread：地理编码与海拔回退（"open-meteo 在中国境内难以访问"）](https://zread.ai/mekos2772/ios-location-spoofer/21-geocode-and-elevation-fallbacks)
4. [wttr.in 宕机记录 #1068（21 秒连不上）](https://github.com/chubin/wttr.in/issues/1068) ／ [#1092（宕机约一周）](https://github.com/chubin/wttr.in/issues/1092)
5. [MET Norway FAQ（403/429 与 User-Agent 规则、只支持 HTTPS、支持 gzip、20 req/s）](https://api.met.no/doc/FAQ)
6. [MET Norway Terms of Service（UA 须含 App 名+联系方式）](https://docs.api.met.no/doc/TermsOfService)
7. [moji-weather skill：明确禁止 wttr.in / Open-Meteo，改走国内源](https://ottermind.ai/zh-CN/skills/moji-weather)

### 国内候选源

8. [nmc.cn 公共 JSON 接口参考（`/rest/weather`、stationid 陷阱、9999 哨兵、img 天气码）](https://git.nite07.com/nite/skills/src/branch/main/china-weather-query/references/nmc-api.md)
9. [中央气象台 `/rest/weather` 与 `/rest/real` 用法（社区帖）](https://linux.do/t/topic/170114)
10. [中国天气网 `d1.weather.com.cn` 抓包整理（需 Referer + cityId）](https://blog.csdn.net/weixin_44495599/article/details/121481336) ／ [实测帖：不加 Referer 直接 403](https://2libra.com/post/sharing-discoveries/0xxf2L7)
11. [和风天气降价公告（2025-03 起每月 5 万次免费，需 Key）](https://blog.qweather.com/post/update-pricing-253/) ／ [使用教程](https://nnkn.fun/03.tutorial/03.weather/03.qweather-tutorial)
12. [彩云天气 API 价目表（免费版 10000 次、QPS 1）](http://www.caiyunai.com/api/weather_intro.html) ／ [官方接口文档](https://docs.caiyunapp.com/weather-api/v2/v2.6/2-minutely.html)

### Android 网络栈与超时语义

13. [Gracker/android-internals-wiki · 12.1 Android 网络与 TLS 性能优化（`connectTimeout` 不含 DNS、不含完整调用；取消不保证中断同步 DNS）](https://github.com/Gracker/android-internals-wiki/blob/master/src/part2-performance/ch12-apk-network/01-android-network-tls-performance.md)
14. [Gracker/android-internals-wiki · 24.5 移动网络连接韧性（OkHttp 5.4.0 默认 Fast Fallback，250ms 竞速；私有 DNS / TTL / 冷 DNS 口径）](https://github.com/Gracker/android-internals-wiki/blob/master/src/part5-app/ch24-io-network/05-mobile-network-connection-resilience.md)
15. [火山引擎：Retrofit 超时不生效——多 IP 每个各占一次 `connectTimeout`，含重试的总耗时可达 30s+](https://www.volcengine.com/article/4197865)
16. [StackOverflow：Android 4.4 起 `HttpURLConnection` 基于 OkHttp，且各版本内置 OkHttp 版本表](https://stackoverflow.com/questions/54999057/is-okhttp-part-of-android-or-not)
17. [StackOverflow：`OkHttpClient.callTimeout` 覆盖 DNS+连接+读写全程](https://stackoverflow.com/questions/55122236/okhttp3-never-timeout-on-slow-internet)
18. [StackOverflow：强制 `HttpURLConnection` 走 IPv4（Jelly Bean 上 IPv6→IPv4 回退接近一分钟）](https://stackoverflow.com/questions/17305974/forcing-httpurlconnection-to-ipv4-only)
19. [expo#47049：OkHttp 无 Happy Eyeballs/fastFallback，坏 IPv6 网络下图片卡死而浏览器正常](https://github.com/expo/expo/issues/47049)
20. [AOSP DnsResolver：DoT 重校验与"传输不可用至少 5 分钟"状态机](https://gitlab.e.foundation/e/os/android_packages_modules_DnsResolver/-/commits/8823d35cc7efb70e017edba0c73a448f9128220e)

### GZIP

21. [Android Developers Blog · Android's HTTP Clients（Gingerbread 起透明 gzip；`Content-Length` 是压缩后长度）](https://android-developers.googleblog.com/2011/09/androids-http-clients.html)
22. [AOSP libcore 提交：`transparentGzip` 只在请求头没有 `Accept-Encoding` 时由框架接管](https://android.googlesource.com/platform/libcore.git/+/50ae32218918eae80298bd1ab8e4f588bbbabdb2%5E%21/)

### 弱网工程手法

23. [RFC 8305 · Happy Eyeballs v2（Resolution Delay 50ms、Connection Attempt Delay 250ms）](https://datatracker.ietf.org/doc/html/rfc8305)
24. [APNIC Blog：各实现中 Happy Eyeballs 的现状（HEv2 流程细节）](https://blog.apnic.net/2025/10/07/analysing-the-state-of-happy-eyeballs-implementations/)
25. [RFC 5861 · `stale-while-revalidate` / `stale-if-error`](https://datatracker.ietf.org/doc/html/rfc5861)
26. [web.dev · Keeping things fresh with stale-while-revalidate](https://web.dev/articles/stale-while-revalidate)
27. [Dean & Barroso, *The Tail at Scale*（对冲请求的原始论述）](https://research.google/pubs/pub40801/)
28. [自适应 Hedged Request 降低 74% p99 延迟（中文解读，含 DDSketch 分位数估计）](https://www.toutiao.com/article/7650021957907497524/)
29. [hedge-python：按 endpoint 学习 p90 再决定对冲时机（工程实现参考）](https://pypi.org/project/hedge-python/0.3.0/)

---

## 附录：本机实测记录

> 环境：Android/Termux，全部流量经 `127.0.0.1:7890` 代理；**体积可信、耗时仅量级参照**。

### A. 分段耗时（同一 URL 冷/热对比）

| 请求 | dns | tcp | tls | ttfb | total |
|---|---|---|---|---|---|
| `api.open-meteo.com` 首次 | 0.00005s | 0.001s | **3.939s** | 4.198s | 4.198s |
| `api.open-meteo.com` 全量（后续样本） | — | — | — | — | **1.45~1.62s** |

→ 冷连接成本 ≈ 4s，复用后 ≈ 1.5s。**连接建立才是主战场。**

### B. 体积与 gzip

| 源 / 接口 | 传输（原样） | 带 `Accept-Encoding: gzip` |
|---|---|---|
| Open-Meteo 全量预报 | 6,983 B | **1,554 B** |
| `wttr.in/…?format=j1` | 39,144 B | **39,144 B（不压缩）** |
| `api.met.no/…/compact` | 39,922 B | **2,780 B** |
| `www.nmc.cn/rest/weather` | 11,293 B | 2,414 B（服务端未压缩） |

→ met.no 的 gzip 收益 14×（不压缩要 4.82s，压缩后 1.46s）；**wttr.in 收益 0**。

### C. 国内候选源连通性

| 接口 | 结果 |
|---|---|
| `www.nmc.cn/rest/province/all` | 200 · 0.34s · 2,428 B |
| `www.nmc.cn/rest/weather?stationid=Wqsps` | 200 · 0.70s · 11,293 B（7 天预报 + 实况 + AQI） |
| `www.nmc.cn/rest/weather?stationid=54511` | 200 但 `data:""`（**站号用错，静默失败**） |
| `d1.weather.com.cn/sk_2d/101010100.html` 无 Referer | **403** |
| `d1.weather.com.cn/sk_2d/101010100.html` 带 Referer | 200 · 0.11s · 382 B |
| `historical-forecast-api.open-meteo.com` | 200（可作 429 备份主机的佐证） |

### D. 复现命令

```bash
# 分段计时
curl -o /dev/null -w "dns=%{time_namelookup} tcp=%{time_connect} tls=%{time_appconnect} ttfb=%{time_starttransfer} total=%{time_total} got=%{size_download}\n" --max-time 30 "$URL"

# 体积 vs gzip
curl -s -o /dev/null -w "plain=%{size_download}\n" --max-time 30 "$URL"
curl -s -o /dev/null --compressed -w "gzip=%{size_download}\n" --max-time 30 "$URL"

# 双栈诊断
curl -4 -o /dev/null -w "v4=%{time_connect}\n" "$URL"; curl -6 -o /dev/null -w "v6=%{time_connect}\n" "$URL"

# Android 侧
adb shell settings get global private_dns_mode
adb shell dumpsys connectivity | grep -iE "DnsAddresses|LinkAddresses|VPN"
```
