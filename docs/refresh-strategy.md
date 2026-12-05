# 日览 · 天气与信息流刷新策略

> 目标：在**不触发限流、不明显烧电池**的前提下，把天气与各板块信息的更新速度做到数据源允许的上限。
> 日期：2026-11-20（北京时间）｜对象：个人自用 `app.rilan.daily`（Kotlin Compose，本机运行）
> 方法：官方文档 + 本机实测（Termux `curl`，北京坐标 39.9042, 116.4074）+ 逐源响应头探测。
> 实测只在单机、单网络、单时段（00:10–00:22）完成，延迟与字节数量级可信，但不应被当成 SLA。

---

## 一、结论：可直接照做的参数

### 1.1 参数表

| 模块 | 推荐间隔 | 超时（connect / read） | 触发条件 | 备注 |
|---|---|---|---|---|
| 天气 · 实时轻量（`current=`） | **60 秒** | 3s / 5s | 仅前台可见时 | 数据本身 15 分钟才变一次；回前台、下拉刷新立即执行（最小 5s） |
| 天气 · 全量（current + daily + hourly） | **10 分钟** | 4s / 8s | 前台 | 模型 run 发布后建议再等 10 分钟拉 |
| 空气质量（单独接口） | **30 分钟** | 3s / 5s | 前台 | CAMS 为小时级，`current.interval=3600` |
| 热榜（微博/知乎/百度/B站/抖音） | **3 分钟**（Wi-Fi）<br>**5 分钟**（蜂窝） | 5s / 8s | 前台 | 接口无缓存头，每次都是全量 JSON |
| RSS · 快讯源（IT之家/中新网/掘金/量子位/少数派） | **10 分钟** | 5s / 10s | 前台 | 必须带 `If-None-Match` / `If-Modified-Since` |
| RSS · 全内容/低频源（爱范儿/机核/4hou/Solidot） | **60 分钟** | 5s / 12s | 前台 | 单次响应 60–160 KB，是流量大头 |
| 定位 | **10 分钟**或位移 > 500m | — | 前台 | 逆地理编码只在城市变化时做 |
| 全局并发 | 8，单域名 ≤ 2 | — | — | 保持现有 8 路，但按域名限流 |
| 失败重试 | 1 次，退避 2s；429 → 30s 起指数退避 | — | — | 最多 3 次，之后降频并显示旧数据 |

### 1.2 关键结论：天气「快」的瓶颈不在轮询频率

- Open-Meteo 的 `current` 对象自带 `"interval": 900`（15 分钟），官方文档也写明 **Current conditions are based on 15-minutely weather model data**。
- 本机实测：00:19–00:22 连续 7 次请求（约每 30 秒一次），`current.time` 始终是 `2026-11-20T00:15`，温度始终 `1.3 ℃`——**30 秒轮询拿到的 JSON 与 60 秒完全一样**。
- 因此：**60 秒已经是对数据源的 15 倍过采样；改成 30 秒只会让请求数、流量、唤醒次数翻倍，不会让数字更早变化。**
- 真正能让「体感更快」的是另外五件事（优先级从高到低）：
  1. 冷启动/回前台先渲染缓存，再后台刷新（stale-while-revalidate）；
  2. 回前台、下拉刷新强制立即请求，不等定时器；
  3. 去掉 `Connection: close`、不要 `disconnect()`，让 TLS 连接复用；
  4. 空气质量与天气真正并行，且 AQ 只等 2 秒左右；
  5. 全量预报在模型发布后 10 分钟补拉一次（见 §3.2）。
- 若一定要「分钟级降水」：Open-Meteo 在中国区给不了真实雷达外推，`minutely_15` 是小时数据插值（§3.3）。需要这个能力只能接和风天气分钟级降水（§5）。

### 1.3 三档组合（按网络/电量切换）

| 档位 | 实时天气 | 全量天气 | 热榜 | RSS | 估算流量/天 | 估算电量（亮屏每小时） |
|---|---|---|---|---|---|---|
| 极速（Wi-Fi/充电） | 60s | 5min | 2min | 10min / 30min | ≈ 54 MB | ≈ 2%/h |
| **均衡（默认）** | **60s** | **10min** | **3min** | **10min / 60min** | **≈ 40 MB** | **≈ 2%/h** |
| 省流（蜂窝/省电） | 120s | 15min | 10min | 30min / 60min | ≈ 15 MB | ≈ 1%/h |

> 流量按实测 gzip 体积估算，未计 TLS 握手开销；关掉 keep-alive 时每个请求再加约 3–5 KB。

### 1.4 与当前代码的对照（重要）

任务/需求描述里写的是「天气 3 分钟、信息流 6 分钟、定位 30 分钟」，但当前工作区代码已经是另一套值（截至 2026-11-20 00:20 读取）：

- [AppRepository.kt](../app/src/main/java/app/rilan/daily/core/AppRepository.kt#L795)：`WEATHER_FULL_TTL_MS = 10min`、`WEATHER_FAST_INTERVAL_MS = 45s`、`CONTENT_TTL_MS = 2min`、`LOCATION_TTL_MS = 10min`。
- [WeatherClient.kt](../app/src/main/java/app/rilan/daily/data/WeatherClient.kt#L61)：已有 `fetchCurrent()` 轻量实时接口，只取 `current`，走 4s/6s 快超时。
- [Http.kt](../app/src/main/java/app/rilan/daily/data/Http.kt#L91)：已显式 `Accept-Encoding: gzip` 并手动解压；已不再设置 `Connection: close`。
- 仍缺的三件事：① 末尾 `conn.disconnect()` 可能让连接池失效（[Http.kt:107](../app/src/main/java/app/rilan/daily/data/Http.kt#L107)）；② 没有 ETag/Last-Modified 条件请求，304 会被当成错误；③ 热榜与 RSS 共用 2 分钟 TTL，流量被全内容源拖高。

---

## 二、问题 1：Open-Meteo 免费层的速率限制/每日配额

### 2.1 官方原文

- **Terms of Use**：免费 API 非商业使用需满足 **< 10,000 次/天、5,000 次/小时、600 次/分钟**；仅限非商业；数据按 CC BY 4.0；官方保留无预警封禁滥用 IP/应用的权利。
  来源：<https://open-meteo.com/en/terms>
- **Pricing**：免费层 **10,000 次/天、300,000 次/月**，无 uptime 保证；付费层为 1M/5M/50M+ 次每月。
  来源：<https://open-meteo.com/en/pricing>
- 同一页 FAQ 还说明「一次 API 调用」是加权的：**变量超过 10 个、或单个地点时间跨度超过 2 周，会被计为多次调用**（按小数计，如 15 变量 × 2 周 = 1.5 次）。
  来源：<https://open-meteo.com/en/pricing>（How is one API call defined?）

### 2.2 高频轮询（30–60 秒）是否允许？

**允许，而且在配额上非常宽裕**，但不产生新数据（§1.2）。按加权调用算一笔账（实测 `X-RateLimit-Cost`）：

| 方案 | 实时请求/天 | 全量请求/天 | AQ/天 | 加权调用/天 | 占 10,000/天 |
|---|---|---|---|---|---|
| 实时 30s + 全量 10min | 2,880 | 144 | 48 | ≈ 3,317 | 33% |
| **实时 60s + 全量 10min** | **1,440** | **144** | **48** | **≈ 1,877** | **19%** |
| 实时 120s + 全量 15min | 720 | 96 | 24 | ≈ 1,003 | 10% |
| 实时 15s + 全量 10min | 5,760 | 144 | 48 | ≈ 6,197 | 62% |
| 实时 10s + 全量 10min | 8,640 | 144 | 48 | ≈ 9,077 | 91%（危险） |

结论：**30 秒完全合法，60 秒更划算；不要低于 10 秒**（会逼近每日上限，且手机多设备/多进程共享同一出口 IP 时会叠加）。

### 2.3 实测限流响应头

每次响应都带：

```
X-RateLimit-Limit: 600.0
X-RateLimit-Window: 60
X-RateLimit-Remaining: 591.2
X-RateLimit-Reset: 1795104783
X-RateLimit-Cost: 1.5
```

- `X-RateLimit-Limit` 是**每分钟** 600，`Window=60`；`Cost` 随变量数变化（实测：6 个 current 字段 = 1.0，15 个 = 1.5，精简全量 = 2.7，17 daily + 12 hourly 的全量 = 4.6）。
- 所以「每分钟 600 次」实际是**加权 600 单位/分钟**：15 字段的轻量请求理论上最多约 400 次/分钟。
- 每日 10,000 是另一条独立上限；本机没有观察到日维度响应头，需客户端自己记账。

---

## 三、问题 2：`current` 更新频率、各模型频率、`minutely_15` 在中国

### 3.1 `current` 是 15 分钟粒度

- 官方文档：「**Current conditions are based on 15-minutely weather model data.** Every weather variable available in hourly data is available as current condition as well.」
  来源：<https://open-meteo.com/en/docs>（Current Weather 一节）
- 实测响应里 `current.interval = 900`，`current.time` 只按 00/15/30/45 分跳变。
- **含义**：轮询到 1 分钟内只能让「模型更新后尽快被看到」，不能让数值提前变化。

### 3.2 各模型更新频率（决定全量刷新节奏）

官方模型表（<https://open-meteo.com/en/docs> 与 <https://open-meteo.com/en/docs/model-updates>）：

| 模型 / API 值 | 提供方 | 分辨率 | 更新频率 |
|---|---|---|---|
| `best_match`（默认，自动挑最高分辨率） | 多源自动 | 1–11 km | 跟随被选中的模型 |
| `ecmwf_ifs025`（IFS） | ECMWF | 9–25 km | **每 6 小时** |
| `icon_seamless` / `icon_global` | DWD | 2–11 km | **每 3 小时** |
| `gfs_seamless` / `gfs_global` | NOAA | 3–25 km | **每 1 小时** |
| `cma_grapes_global`（CMA GFS GRAPES） | 中国气象局 | 15 km，10 天 | **每 6 小时** |

- 以上模型 ID 均已实测 `HTTP 200`（`models=` 参数直接返回该模型数据）。
- 官方还提示：模型状态页显示「Update Available」后，**建议再等 10 分钟**再请求，因为多台冗余服务器是最终一致的；模型元数据 API 不会计入每日/每月配额。
  来源：<https://open-meteo.com/en/docs/model-updates>
- **对 App 的含义**：全量预报 10 分钟一拉已经足够；若想更贴近模型发布，可在 `:00/:05/:10…` 固定节拍上拉，或读元数据 API 的 `last_run_availability_time` 后 +10 分钟。

### 3.3 `minutely_15` / `forecast_minutely_15` 在中国区：有数据，但是插值

- 官方原文：「15-minutely data is based on NOAA RRFS for North America and DWD ICON-D2 / Météo-France AROME for Central Europe. **If 15-minutely data is requested for other regions data is interpolated from 1-hourly to 15-minutely.**」
  来源：<https://open-meteo.com/en/docs>（15-Minutely Parameter Definition）
- 官方 Features 页同样写明：「15-minutely data is available for Central Europe and North America, interpolated from hourly model output elsewhere.」
  来源：<https://open-meteo.com/en/features>
- 实测北京 `minutely_15=precipitation,precipitation_probability` 能正常返回 15 分钟数组（8 步 618 B），但**它不是雷达外推的临近预报，只是小时降水插值**，不能当「20 分钟后下雨」用。
- `forecast_minutely_15` 是**步数**参数（默认从当前 15 分钟开始取多少个点），不是开关。

### 3.4 轻量实时请求 URL 示例（北京）

```bash
# 推荐：8 个实时字段，实测 580 B（gzip 约 342 B），单次配额成本 1.0
curl --compressed 'https://api.open-meteo.com/v1/forecast?latitude=39.9042&longitude=116.4074&current=temperature_2m,apparent_temperature,relative_humidity_2m,precipitation,weather_code,wind_speed_10m,wind_direction_10m,is_day&timezone=Asia%2FShanghai'
```

响应（节选，实测）：

```json
{"latitude":39.89455,"longitude":116.35983,
 "current_units":{"time":"iso8601","interval":"seconds","temperature_2m":"°C"},
 "current":{"time":"2026-11-20T00:00","interval":900,
   "temperature_2m":1.3,"apparent_temperature":-3.9,"relative_humidity_2m":33,
   "precipitation":0.00,"weather_code":0,"wind_speed_10m":11.8,
   "wind_direction_10m":332,"is_day":0}}
```

```bash
# 全量（含 daily/hourly），精简字段实测 7,892 B（gzip 1,668 B），配额成本 2.7
curl --compressed 'https://api.open-meteo.com/v1/forecast?latitude=39.9042&longitude=116.4074&current=temperature_2m,relative_humidity_2m,apparent_temperature,is_day,precipitation,weather_code,cloud_cover,pressure_msl,surface_pressure,wind_speed_10m,wind_direction_10m,wind_gusts_10m&daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise,sunset,precipitation_sum,precipitation_probability_max&hourly=temperature_2m,precipitation_probability,precipitation,weather_code,cloud_cover&timezone=Asia%2FShanghai&forecast_days=7&past_days=1'
```

```bash
# 空气质量（单独接口），实测 386 B（gzip 276 B），current.interval = 3600
curl --compressed 'https://air-quality-api.open-meteo.com/v1/air-quality?latitude=39.9042&longitude=116.4074&current=pm10,pm2_5,us_aqi&timezone=Asia%2FShanghai'
```

- 多城市可一次请求：`latitude=39.90,31.23&longitude=116.40,121.47`（官方参数说明，返回结构变成数组）。
  来源：<https://open-meteo.com/en/docs>
- 空气质量模型 CAMS Global 的更新频率是**每 12 小时**（<https://open-meteo.com/en/docs/model-updates>），所以 AQ 30 分钟一拉已经远超数据更新速度，没必要跟天气同频。

---

## 四、问题 3：缓存头 / ETag / 官方轮询建议

### 4.1 实测：Open-Meteo 不返回任何缓存头

对 `api.open-meteo.com` 与 `air-quality-api.open-meteo.com` 的响应头逐项检查，只有：

```
HTTP/1.1 200 OK
Content-Type: application/json; charset=utf-8
Transfer-Encoding: chunked
X-RateLimit-*: ...
```

**没有** `Cache-Control`、`ETag`、`Last-Modified`、`Expires`、`Age`、`Vary`。因此：

- 不存在「用 If-None-Match 换 304」的省流量路径；
- 也不存在服务端缓存语义，**客户端必须自己定 TTL**；
- 第三方对公开 API 的抽样也发现 Open-Meteo 属于「一个缓存头都不发」的 31%：<https://publicapis.dev/blog/api-caching>

### 4.2 官方/社区对轮询间隔的说法

- Open-Meteo 没有「必须 ≥N 秒」的官方轮询建议，只给了配额（§2.1）与「模型发布后等 10 分钟」（§3.2）。
- 可对照的官方实践是和风天气的缓存建议表：实时天气**缓存 10–30 分钟**（其更新频率 5–10 分钟）、分钟降水 5–10 分钟、预警 5–20 分钟。
  来源：<https://dev.qweather.com/docs/best-practices/cache/>
- RSS 侧的传统约定是聚合器约每小时检查一次，源可用 `<ttl>` 声明缓存分钟数。
  来源：<https://www.rssboard.org/rss-profile>（4.1.1.18 ttl）

### 4.3 客户端缓存建议（因为没有 ETag）

1. 以 `current.time` 作为版本号：时间戳相同就**不重绘**（避免 60 秒闪一下同样的数字）。
2. 全量数据本地持久化（Room/DataStore），冷启动先读缓存再请求。
3. 为每个源维护 `lastFetchedAt + lastBodyHash`；内容哈希不变就跳过解析与列表更新。
4. 若将来换 OkHttp，可加本地 `Cache` 只对**有缓存头的源**生效；Open-Meteo 这种无头响应不要指望 HTTP 缓存。

---

## 五、问题 4：中国区更快/更细的免费或自建替代源

| 源 | 是否要 Key | 免费额度 | 更新频率 | 分钟级降水 | 覆盖/精度 | 结论 |
|---|---|---|---|---|---|---|
| **Open-Meteo** | 否 | 10,000 次/天、300,000/月 | current 15min 步长；模型 1–6h | ❌ 中国区为插值 | 全球；北京约 11–25km | ✅ **继续做主源** |
| **和风天气 QWeather** | 是（JWT/API Key + 专属 Host） | 每月前 **50,000 次 0 元**，之后 0.0007 元/次 | 实况 5–10min；分钟降水 5min；预警 3min | ✅ 中国 1km、未来 2h、每 5min | 中国最好；全球也有 | ✅ **只建议接「分钟级降水」** |
| 彩云天气 | 是 | 免费 10,000 次/**年**（QPS 1）；付费 25 元/万次（QPS 8） | 实况/分钟降水 **30s** | ✅ 未来 2h 逐分钟 | 中国 1km | ⚠️ 免费额度不够轮询；付费才值得 |
| 高德开放平台 | 是（个人实名） | 个人认证 **5,000 次/月**（未认证 0） | 文档只回 `reporttime`，不承诺 | ❌ | adcode 行政区，不是任意坐标 | ❌ 不推荐高频 |
| 百度地图 | 是（AK） | 个人 **5,000 次/天**、QPS 3 | 实时天气约 5min | ❌（有预警/AQI） | 支持经纬度/行政区 | ⚠️ 备选，能力不如 OM |
| 中国天气网（d1.weather.com.cn） | 否 | 无文档、无配额承诺 | 实况约 5–10min（实测 00:12 返回 `time:23:50`） | ❌ | 城市码；偶发 `temp:999` 缺测 | ⚠️ 仅兜底，不能当 SLA |
| 自建 Open-Meteo | 否 | 无配额 | 取决于自下载模型 | 同官方 | 全球 | ❌ 个人自用成本过高（服务器+存储+运维） |

### 5.1 各源要点与证据

- **QWeather**
  - 按量计费：天气和基础服务 0–50,000 次/月 0 元，之后 0.0007 元/次；官方公告确认 2025-03-01 起送每月 5 万次免费额度。
    来源：<https://dev.qweather.com/docs/finance/pricing/>、<https://blog.qweather.com/post/update-pricing-253/>
  - 性能页：按量计费订阅 **QPM 3000**、99.5% 月可用性。
    来源：<https://dev.qweather.com/docs/features/performance/>
  - 实况：1 km、分钟级更新；缓存建议表写「更新频率 5–10 分钟、建议缓存 10–30 分钟」。
    来源：<https://dev.qweather.com/docs/api/weather/weather-current/>、<https://dev.qweather.com/docs/best-practices/cache/>
  - 分钟级降水：`GET /v7/minutely/5m`，中国 1 km、未来 2 小时、**每 5 分钟更新**。
    来源：<https://dev.qweather.com/docs/api/minutely/minutely-precipitation/>
  - 429 处理：官方要求指数退避，并明确「不要连续重试错误请求」。
    来源：<https://dev.qweather.com/docs/best-practices/optimize-requests/>
  - 接入成本：注册 + 创建项目/凭据 + 获取专属 API Host + 注明来源；对个人 App 是一天内的活。
  - **额度测算**：只接分钟降水、5 分钟一拉 = 288 次/天 ≈ 8,640 次/月，占免费额度 17%，完全够。
- **彩云**
  - 免费版：10,000 次调用（**额度有效期一年**，QPS 1），仅学生/天气爱好者；付费 25 元/万次、QPS 8。
  - 实况与分钟级降水均标称 **每 30 秒更新一次**，分钟级覆盖未来 2 小时。
    来源：<https://caiyunai.com/api/weather_intro.html>
  - **额度测算**：5 分钟一拉 = 105,120 次/年，免费 1 万次只够 34 天；付费约 263 元/年，对个人 App 不划算。
- **高德**
  - 个人认证开发者天气查询 **5,000 次/月、QPS 3**；未认证 0。2025-05-20 起取消日配额、保留月配额。
    来源：<https://lbs.amap.com/pages/base_service_price>
  - 天气接口按 adcode 查，返回 `reporttime`，文档未承诺更新频率。
    来源：<https://lbs.amap.com/api/webservice/guide/api/weatherinfo>
  - **5,000 次/月 ≈ 166 次/天**，连 3 分钟一拉的零头都不够，直接排除。
- **百度**
  - 国内天气查询：个人开发者 **5,000 次/日、QPS 3**。
    来源：<https://lbsyun.baidu.com/solutions/privilege>
  - 接口支持经纬度，返回实时 + 7 天 + 24 小时 + AQI/预警。
    来源：<https://lbsyun.baidu.com/docs/webapi?title=weatherinquiry/weather/advanced>
  - 官方文章称高频实时天气「可达到每 5 分钟更新一次」。
    来源：<https://cloud.baidu.com/article/290713>
  - 能力不优于 Open-Meteo，却多一个 AK 与实名，**不推荐**。
- **中国天气网（非官方接口）**
  - 常用 `http://d1.weather.com.cn/weather_index/{城市码}.html`，返回 JSONP（`var cityDZ/dataSK/dataZS=...`），免费、无 Key；社区已有封装说明。
    来源：<https://www.npmjs.com/package/weather-china-mcp>
  - 本机实测：北京 `101010100` 返回 5.4 KB；00:12 时 `dataSK.time` 为 `23:50`（约 20 分钟延迟），且 `cityDZ.temp` 出现 `999` 缺测值。
  - 结论：**只能做兜底展示**，不能做高频轮询依据，更不能当 SLA。

### 5.2 最终建议

1. **天气主源保持 Open-Meteo**：免 Key、15 分钟粒度、配额足够 60 秒轮询，且已经跑通。
2. **若需要「几点几分下雨」**：只接 QWeather 的 `/v7/minutely/5m`（5 分钟更新、1 km、免费额度覆盖），不要接它的实况（Open-Meteo 已够，且实况也要 5–10 分钟）。
3. **其余（彩云/高德/百度/中国天气网）不接**：免费额度、更新频率、稳定性三方面都不如现有组合。
4. **不建议自建 Open-Meteo**：省不下钱，运维成本远高于每年几十元。

---

## 六、问题 5：移动端 RSS/JSON 信息流加速实践

### 6.1 连接复用：收益最大、改动最小

本机实测（同一 URL，北京 → Open-Meteo）：

| 方式 | 首包/总耗时 |
|---|---|
| 新建 TLS 连接（每次 `Connection: close`） | 0.73 s / 0.98 s / **2.76 s**（三次） |
| 复用同一连接（HTTP/1.1 keep-alive） | 首请求 1.04 s，之后 **0.23 s / 0.24 s** |

- 结论：**复用连接每次省 0.5–2.5 秒**，比把间隔从 60 秒改到 30 秒有用得多。
- HTTP/1.1 默认就是持久连接（RFC 9112 §9.3）：<https://www.rfc-editor.org/rfc/rfc9112.html>
- Android 的 `HttpURLConnection` 自带连接池；官方博客说明从 Android 2.3 起还会自动加 `Accept-Encoding: gzip` 并解压。
  来源：<https://android-developers.googleblog.com/2011/09/androids-http-clients.html>
- **坑**：`HttpURLConnection.disconnect()` 可能关闭底层 socket、让连接池复用失效（Android 文档：may close the underlying socket if a persistent connection is otherwise idle）。
  来源：<https://developer.android.com/reference/java/net/HttpURLConnection#disconnect()>
  当前 [Http.kt:107](../app/src/main/java/app/rilan/daily/data/Http.kt#L107) 在 `finally` 里 `disconnect()`，建议去掉，或直接换 OkHttp（连接池 + HTTP/2）。
- 手动设置 `Accept-Encoding: gzip` 会关闭 Android 的透明解压，必须像现在这样自己判断 `Content-Encoding` 再 `GZIPInputStream`——现有实现是对的。

### 6.2 条件请求：15 个 RSS 源实测 10 个，5 个支持 304、1 个验证头失效

条件请求的语义见 RFC 9110 §13（`If-None-Match` / `If-Modified-Since` → 304）：
<https://www.rfc-editor.org/rfc/rfc9110.html>

本机逐源实测（带浏览器 UA/Referer，2026-11-20 00:13 左右）：

| 源 | ETag | Last-Modified | 带验证头实测 | 单次体积（压缩后） | 结论 |
|---|---|---|---|---|---|
| IT之家 `ithome.com/rss/` | ❌ | ✅ | **304** | 77 KB | 用 `If-Modified-Since` |
| 少数派 `sspai.com/feed` | ❌ | ❌ | 200 | 6.2 KB | 只能靠 TTL |
| Solidot `solidot.org/index.rss` | ❌ | ❌ | 200 | 22 KB | 只能靠 TTL |
| 爱范儿 `ifanr.com/feed` | ❌ | ❌ | 200（`max-age=300`） | **160 KB**（解压 552 KB） | 降频到 60min |
| 中国新闻网 `chinanews.com.cn/rss/scroll-news.xml` | ✅ | ✅ | **304** | 17 KB | 条件请求 |
| 人民网 `people.com.cn/rss/politics.xml` | ✅（失效） | ✅（2025-06-05） | **200（382 KB）** | 133 KB | **已停更，建议移除** |
| 掘金 `juejin.cn/rss` | ✅ | ❌ | **304** | 5.4 KB | 条件请求 |
| 量子位 `qbitai.com/feed` | ✅ | ❌ | **304** | 6.8 KB | 条件请求 |
| 机核 `gcores.com/rss` | ✅ | ❌ | **304** | 130 KB | 条件请求 + 降频 |
| 4hou `4hou.com/feed` | ❌ | ❌ | 200（`no-cache`） | 63 KB | 降频到 60min |
| V2EX `v2ex.com/index.xml` | — | — | 连接超时（本机） | — | 未确认：真机再验 |
| Seebug `paper.seebug.org/rss/` | — | — | 301 跳转 | — | 未确认：跟随后再验 |
| 橘鸦 `daily.juya.uk/rss.xml` | — | — | 连接超时（本机） | — | 未确认：真机再验 |

要点：

1. **IT之家只有 Last-Modified，没有 ETag**——只发 `If-None-Match` 不会 304，必须发 `If-Modified-Since`。
2. **人民网的 ETag/Last-Modified 是坏的**：带 `If-None-Match` 仍返回 200 + 382 KB，且 Last-Modified 停在 2025-06-05，说明源已停更，按 10 分钟一拉会白拉约 19 MB/天。
3. **多数派（少数派/Solidot/爱范儿/4hou）完全没有验证头**，靠条件请求省不了流量，只能靠「分源 TTL + 增量合并」。
4. 当前代码 [Http.kt:98](../app/src/main/java/app/rilan/daily/data/Http.kt#L98) 把非 2xx 一律当错误抛出，**304 会被抛异常**；加条件请求时必须先特判 `304` 并返回缓存。

### 6.3 热榜接口：全部无缓存头，且必须带 Referer

| 接口 | 实测状态 | 体积（压缩后） | 缓存头 | 备注 |
|---|---|---|---|---|
| 微博 `weibo.com/ajax/side/hotSearch` | 200（带 Referer） | 3.7 KB | 无 | 无 Referer 时 403 |
| 知乎 `api.zhihu.com/topstory/hot-lists/total` | 200（带 Referer） | 21 KB | `no-store, no-cache` | `limit=50`，改 20 可省约 40% |
| 百度 `top.baidu.com/api/board` | 200 | 20.2 KB | 无 | 全量 JSON |
| B 站 `api.bilibili.com/x/web-interface/popular` | 200 | 10.8 KB | `no-cache` | — |
| 抖音 `iesdouyin.com/.../hotsearch/billboard/word/` | 200 | 1.9 KB | 无 | — |

**结论**：热榜没有条件请求可用，只能控制频率 + 控制条数（知乎 `limit`），并把 5 个源的真实体积算进预算（一轮合计约 57 KB，见 §7）。

### 6.4 分源 TTL 与增量合并

- 快讯类（IT之家、中新网、掘金、量子位）：10 分钟。
- 全内容/低频类（爱范儿、机核、4hou、Solidot）：60 分钟；`ifanr` 单次 160 KB，是最大头。
- 停更/失效源（人民网、可能的 V2EX/橘鸦）：先移除或在设置里标注「疑似停更」。
- 合并：以 `guid`/`link` 为主键去重，只对新条目插入；列表用 `diff` 更新，避免整表重绘。
- 可见性优先：`ON_RESUME` 时对「超过 TTL 的源」立刻刷新，其余按计划；`ON_STOP` 取消全部轮询。
- 抖动：每个源加 ±10% 随机抖动，避免每 10 分钟同一秒同时打 16 个请求。

---

## 七、问题 6：电池/流量代价与推荐组合

### 7.1 请求数与流量（按实测体积）

| 实时天气间隔 | 请求/天 | 流量/天（gzip 342 B） | 加上全量 10min + AQ 30min |
|---|---|---|---|
| 30 s | 2,880 | 0.98 MB | ≈ 1.52 MB/天 |
| **60 s** | **1,440** | **0.49 MB** | **≈ 1.03 MB/天** |
| 120 s | 720 | 0.25 MB | ≈ 0.79 MB/天 |

- 全量（精简版 1,668 B gzip）：10 分钟一拉 = 0.54 MB/天；5 分钟 = 1.08 MB/天；3 分钟 = 1.80 MB/天。
- AQ（276 B gzip）：30 分钟 = 0.013 MB/天。
- **天气合计（均衡档）≈ 1.05 MB/天 ≈ 31 MB/月**；30 秒档 ≈ 1.5 MB/天 ≈ 46 MB/月。
- 若不复用连接，每个请求再加约 3–5 KB TLS 开销：60 秒档会从 0.49 MB 变成 **5–7 MB/天**——这就是 keep-alive 的价值。

### 7.2 信息流流量

| 类别 | 间隔 | 流量/天 | 说明 |
|---|---|---|---|
| 热榜 5 源 | 2 min | **41.4 MB** | 一轮 57 KB × 720 轮 |
| 热榜 5 源 | 3 min | **27.6 MB** | 一轮 57 KB × 480 轮 |
| 热榜 5 源 | 5 min | 16.6 MB | 蜂窝默认 |
| 热榜 5 源 | 10 min | 8.3 MB | 省流档 |
| RSS（推荐 TTL + 条件请求 + 移除人民网） | 10/60 min | ≈ **11 MB** | 爱范儿 3.9 + IT之家 2.3 + 4hou 1.5 + Solidot 1.1 + 机核 1.0 + 其余 1.2 |

- 均衡档合计：天气 1.05 + 热榜 27.6 + RSS 11 ≈ **40 MB/天 ≈ 1.2 GB/月**。
- 极速档（热榜 2 min + 全量 5 min）≈ **54 MB/天**。
- 省流档（热榜 10 min + 全量 15 min + RSS 30/60 min）≈ **15 MB/天**。

### 7.3 电量估算（按射频尾部能耗上限）

- 移动网络每次「唤醒—传输—尾部保持」的无线能耗，经典测量为**每次 15–20 J**（Radio Tail，MobiCom 2012 幻灯片）。
  来源：<https://sigmobile.org/mobicom/2012/slides/Navda.pdf>
- 按 15 Wh（≈54 kJ）电池、每次 17.5 J 估算，**亮屏且持续轮询**时：
  - 30 秒：120 次/h × 17.5 J ≈ 0.58 Wh/h ≈ **4%/h**
  - **60 秒：60 次/h ≈ 0.29 Wh/h ≈ 2%/h**
  - 120 秒：30 次/h ≈ **1%/h**
- 这是上限估算（实际 LTE/5G + 连接复用 + 系统合并唤醒会更低），但足以说明：**30 秒轮询的耗电是 60 秒的两倍，而数据并不会更早更新**。
- 熄屏/后台时不要轮询：Doze 会挂起网络访问，后台任务应交给 WorkManager（最小 15 分钟周期）。
  来源：<https://developer.android.google.cn/training/monitoring-device-state/doze-standby?hl=zh-cn>
- 建议加一个「仅亮屏前台轮询」开关（默认开），并在电量低于 20% 或系统省电模式时把间隔 ×2。

### 7.4 推荐组合（最终）

| 场景 | 实时天气 | 全量 | AQ | 热榜 | RSS | 定位 |
|---|---|---|---|---|---|---|
| Wi-Fi / 充电 | 60s | 5min | 15min | 2min | 10/30min | 10min |
| **默认（均衡）** | **60s** | **10min** | **30min** | **3min** | **10/60min** | **10min** |
| 蜂窝 / 省电 | 120s | 15min | 60min | 10min | 30/60min | 30min |

---

## 八、风险与 App 侧必须处理的事项

### 8.1 429 与限流

- Open-Meteo 超限返回 429；客户端应读 `X-RateLimit-Remaining` / `X-RateLimit-Reset`，在 Reset 前不发新请求。
- 退避策略：首次 429 → 等 30 秒；仍 429 → 60 秒 → 120 秒，最多 3 次，然后降级到 5 分钟并显示「数据可能不是最新」。
- 当前 [Http.kt:127](../app/src/main/java/app/rilan/daily/data/Http.kt#L127) 只把 429 变成一句中文错误，没有退避与自动恢复；建议在仓库层实现。
- QWeather 官方也要求 429 指数退避，理由相同（避免被当攻击封号）：
  <https://dev.qweather.com/docs/best-practices/optimize-requests/>

### 8.2 配额记账

- 10,000/天是**加权**的：轻量 1.0、精简全量 2.7、大全量 4.6。按均衡档约 1,900/天，安全余量 5 倍。
- 同一出口 IP 的多台设备/多个进程共享额度；若在模拟器、平板同时跑，需要把预算乘以设备数。
- 建议在设置页显示「今日估算调用量」，超过 5,000 自动把实时间隔改为 120 秒。

### 8.3 缓存与 304

- Open-Meteo 无 ETag，用 `current.time` + 内容哈希做客户端版本控制，值不变就不重绘。
- 给 RSS 加条件请求后，必须让 `Http` 能返回「304 命中」这一状态；当前非 2xx 即抛异常的逻辑要改（[Http.kt:98](../app/src/main/java/app/rilan/daily/data/Http.kt#L98)）。
- 每个源保存 `etag` / `lastModified` 与上次解析结果，404/410 的源标记失效。

### 8.4 失败降级

| 失败点 | 降级动作 |
|---|---|
| 实时天气失败 | 保留上次温度，60 秒后重试；连续 3 次失败改为 5 分钟 |
| 全量失败 | 保留旧预报，10 分钟后重试；不影响实时卡片 |
| AQ 失败 | 2 秒内丢弃，不阻塞天气（现有逻辑已如此） |
| 热榜单源失败 | 只保留该板块旧数据，其余板块照常 |
| RSS 单源失败 | 指数退避到 1 小时，不拖慢整轮（现有 8 路 async 已隔离） |
| 全部网络失败 | 显示缓存 + 最后更新时间 + 「重试」按钮 |

### 8.5 超时与并发

- 超时必须 **小于** 轮询间隔：全量 11 秒读超时 + 6.5 秒连接超时，最坏 17.5 秒，已经超过 10 分钟间隔的 1/30，且在弱网下会与下一次 tick 重叠。建议 4s/8s，并用整体 `withTimeout(10s)` 兜底。
- 8 路并发保留，但按域名限制 2 路；热榜 5 个域名可并行，RSS 源分两批（每批 ≤8）。
- 所有请求加 `CancellationException` 透传，切后台立即取消。

### 8.6 合规与可持续性

- Open-Meteo 免费层仅限**非商业**；个人自用没问题，一旦加广告/订阅就违反条款（<https://open-meteo.com/en/terms>）。
- 数据是 CC BY 4.0，App 内应注明「Weather data by Open-Meteo.com」。
- QWeather 要求在产品中注明来源，且 GeoAPI 数据禁止缓存（<https://dev.qweather.com/docs/terms/attribution/>）。
- 热榜接口是网页/第三方 API，随时可能改字段或封 UA；不要把热榜失败当作致命错误，保持每源独立。

### 8.7 中国网络环境

- Open-Meteo 服务器在欧/北美（<https://open-meteo.com/en/pricing>：「Servers are located in Europe and North America」）。本机实测 TTFB 0.23–2.76 秒，波动明显，**keep-alive 与短超时比调频率更重要**。
- 若某段时间完全不可达，应回退到缓存并提示，而不是无限重试；可考虑把 QWeather 作为可选备用源（同一套 `WeatherData` 映射）。

---

## 九、证据链接清单

**Open-Meteo**

1. 条款（配额、非商业、CC BY）：<https://open-meteo.com/en/terms>
2. 价格/免费层/加权调用：<https://open-meteo.com/en/pricing>
3. API 文档（current 15 分钟、minutely_15 插值、多坐标）：<https://open-meteo.com/en/docs>
4. 模型更新与元数据 API（+10 分钟建议）：<https://open-meteo.com/en/docs/model-updates>
5. 特性页（15 分钟数据仅欧美）：<https://open-meteo.com/en/features>
6. 公开 API 缓存头抽样（Open-Meteo 无缓存头）：<https://publicapis.dev/blog/api-caching>

**中国源**

7. 和风天气定价（5 万次/月免费）：<https://dev.qweather.com/docs/finance/pricing/>
8. 和风天气降价公告：<https://blog.qweather.com/post/update-pricing-253/>
9. 和风天气缓存建议表：<https://dev.qweather.com/docs/best-practices/cache/>
10. 和风天气性能（QPM 3000）：<https://dev.qweather.com/docs/features/performance/>
11. 和风天气实时天气：<https://dev.qweather.com/docs/api/weather/weather-current/>
12. 和风天气分钟级降水（5 分钟/1km/2h）：<https://dev.qweather.com/docs/api/minutely/minutely-precipitation/>
13. 和风天气错误与退避：<https://dev.qweather.com/docs/best-practices/optimize-requests/>
14. 彩云天气 API 与价目：<https://caiyunai.com/api/weather_intro.html>
15. 高德基础服务计费（个人 5,000/月）：<https://lbs.amap.com/pages/base_service_price>
16. 高德天气查询文档：<https://lbs.amap.com/api/webservice/guide/api/weatherinfo>
17. 百度开发者权益（5,000/天）：<https://lbsyun.baidu.com/solutions/privilege>
18. 百度天气接口文档：<https://lbsyun.baidu.com/docs/webapi?title=weatherinquiry/weather/advanced>
19. 百度天气 5 分钟更新：<https://cloud.baidu.com/article/290713>
20. 中国天气网接口说明（社区）：<https://www.npmjs.com/package/weather-china-mcp>

**HTTP / 移动端**

21. RFC 9110 条件请求：<https://www.rfc-editor.org/rfc/rfc9110.html>
22. RFC 9112 持久连接：<https://www.rfc-editor.org/rfc/rfc9112.html>
23. Android HTTP 客户端（gzip、连接池）：<https://android-developers.googleblog.com/2011/09/androids-http-clients.html>
24. `HttpURLConnection.disconnect()`：<https://developer.android.com/reference/java/net/HttpURLConnection#disconnect()>
25. Android Doze（后台挂起网络）：<https://developer.android.google.cn/training/monitoring-device-state/doze-standby?hl=zh-cn>
26. 射频尾部能耗 15–20 J（MobiCom 2012）：<https://sigmobile.org/mobicom/2012/slides/Navda.pdf>
27. RSS `ttl` 与聚合器习惯：<https://www.rssboard.org/rss-profile>

---

## 附录 A：本机实测原始数据（2026-11-20 00:10–00:22，北京）

| 请求 | 字段 | 原始字节 | gzip 字节 | 配额 cost | TTFB |
|---|---|---|---|---|---|
| `current=` 6 字段 | 温度/体感/湿度/降水/天气码/风速 | 580 | 342 | 1.0 | 0.23–1.04 s |
| `current=` 15 字段 | + 气压/云量/阵风等 | 914 | 455 | 1.5 | 约 1.2 s（首次） |
| 全量（精简） | 15 current + 8 daily + 5 hourly | 7,892 | 1,668 | 2.7 | 约 1.0 s |
| 全量（大） | 15 current + 17 daily + 12 hourly | 16,138 | 3,742 | 4.6 | 约 1.0 s |
| `minutely_15` 8 步 | 降水/概率/天气码 | 618 | — | 1.0 | — |
| 空气质量 | pm10/pm2_5/us_aqi | 386 | 276 | 未返回头 | — |

`current` 采样（每 30 秒一次）：

```
00:19:18  2026-11-20T00:15  1.3 ℃  0  0.0
00:19:49  2026-11-20T00:15  1.3 ℃  0  0.0
00:20:20  2026-11-20T00:15  1.3 ℃  0  0.0
00:20:51  2026-11-20T00:15  1.3 ℃  0  0.0
00:21:23  2026-11-20T00:15  1.3 ℃  0  0.0
00:21:55  2026-11-20T00:15  1.3 ℃  0  0.0
00:22:26  2026-11-20T00:15  1.3 ℃  0  0.0
```

连接复用对比（同一 URL）：

```
keep-alive 第 1 次: connect=0.233  tls=0.504  ttfb=1.038  total=1.038
keep-alive 第 2 次: connect=0      tls=0      ttfb=0.231  total=0.231
keep-alive 第 3 次: connect=0      tls=0      ttfb=0.239  total=0.239
Connection: close #1: total=0.978
Connection: close #2: total=2.763
Connection: close #3: total=0.733
```
