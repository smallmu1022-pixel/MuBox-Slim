# XHTTP 预览分支状态

分支：`feature/xhttp-preview`

## 当前范围

本预览分支完成 MuBox App 层与 Go 内核层两部分的 XHTTP 配置处理与客户端接入：

- VLESS / Trojan 的 `xhttp` / `splithttp` 节点可被解析、归一化、显示和导出。
- Clash YAML 的 `xhttp-opts` / `splithttp-opts` 已保留自定义请求头及 mode、
  分块大小、上传间隔、缓冲条数、填充、禁用 gRPC / SSE 头等选项。
- 运行时出站配置不再丢弃 XHTTP 自定义请求头，交给内核客户端传输使用。
- 已补充对应解析与运行时保留的单元测试（App / Kotlin 侧）。
- Go 内核通过 `slim/kernel-overlay/` 覆盖层接入 XHTTP 客户端传输：选项 schema、
  常量、v2ray 传输注册表、`adapter.V2RayClientTransport` 拨号适配（详见
  `slim/kernel-overlay/README.md`）。
- 附带体积核验记录见 `SIZE_AUDIT.md`；该清单同样只属于本预览分支。

## 内核补齐状态

CI 固定编译 sing-box `v1.15.0-alpha.16`，上游 `transport/v2ray/transport.go`
只注册 HTTP、WebSocket、QUIC、gRPC、HTTPUpgrade。预览分支在不改动 `main` 的
前提下，以内核覆盖层补齐客户端侧实现：

| 落点 | 内容 |
|---|---|
| `constant/v2ray.go` | 新增 `V2RayTransportTypeXHTTP = "xhttp"` 常量。 |
| `option/v2ray_transport.go` | 新增 `V2RayXHTTPOptions`，并接入传输 JSON 联合体的序列化、反序列化与 schema 变体。 |
| `transport/v2ray/transport.go` | 客户端注册表接入 `xhttp`；服务端构造返回明确的不支持错误。 |
| `transport/v2rayxhttp/` | 客户端传输：会话 URL / Host / 头部解析，`packet-up`、`stream-up`、`stream-one` 模式，下载流与上传管道的 `net.Conn` 适配，分块上传循环。 |
| `transport/v2rayxhttp/packet.go` | packet-up 上传重写：单 flusher goroutine、互斥锁/条件变量串行化与背压、有序 seq、失败重试不丢包。 |
| `transport/v2rayxhttp/reality.go` / `reality_no_utls.go` | REALITY 判定：对传入的 `tls.Config` 做 `*tls.RealityClientConfig` 类型断言（with_utls 构建；无该 tag 时恒为 false）。 |
| `transport/v2rayxhttp/*_test.go`、`option/v2ray_transport_xhttp_test.go` | Go 单元测试：EffectiveMode、请求填充、packet writer、conn deadline、options JSON 往返。本地无 Go 1.26.11，未编译运行，需 CI 验证。 |

### EffectiveMode（模式归一化，mihomo 一致）

- 显式配置 `stream-one` / `stream-up` / `packet-up` 时以配置为准。
- `auto` / 空值时：非 REALITY 且无下载侧独立配置 → `packet-up`；REALITY 且无下载侧配置 → 优先 `stream-one`；REALITY 且有 download-settings → `stream-up`。
- download-settings 目前不存在，先按“无”处理，`stream-up` 只走显式配置；REALITY 由传入的 `tls.Config` 识别，无需新增 option 字段，Kotlin 侧无需改动。
- HTTP/2 按 TLS ALPN 协商（TLS 且 ALPN 为空时默认 `h2`；显式 `http/1.1` 时走 HTTP/1.1），不把 NextProtos 写死成 `http/1.1`。
- `NoGRPCHeader` / `NoSSEHeader` / `XPaddingBytes` 已真正进入请求：有 body 的请求默认加 `Content-Type: application/grpc`（`no_grpc_header` 时不加，用户自带 Content-Type 不覆盖）；下载 GET 默认加 `Accept: text/event-stream`（`no_sse_header` 时不加）；填充以 `Referer: <url>?x_padding=<随机串>` 发送，范围串按 mihomo `ParseRange` 解析（默认 `100-1000`），用户自带 Referer 不覆盖。
- conn deadline 已真正接线：`SetDeadline` / `SetReadDeadline` / `SetWriteDeadline` 启动或更新定时器，零值取消；到期记录 `os.ErrDeadlineExceeded` 并调用 `Close()`，关闭下载 body 与上传 pipe，解除 Read / Write 阻塞；任一侧报错经 `fail()` 回传并清理 HTTP idle connection。

CI 在检出内核后、应用 `kernel-slim.patch` 之前复制覆盖层（`Install MuBox kernel
overlay` 步骤）；`android-ci.yml`、`release-apk.yml`、`codeql.yml` 三个 workflow 均已
同步。`codeql.yml` 不应用 slim patch，仅用于 AAR scaffold 编译与静态扫描。

### 尚未验证的连通能力

- **本地环境无法构建内核**：本地为 Go 1.23，而内核模块要求 1.26.11；无 Android
  SDK / NDK，也没有现成 `libbox.aar` 或 APK。覆盖层 Go 代码只经过语法与格式检查，
  **未经本地 `go build` / `go vet` / gomobile 编译**，编译结果以 CI 产物为准。
- **未经真实服务端联网验证**：当前不能声称 Wi-Fi 或蜂窝网络下 XHTTP 已连通。
  帧格式、填充字节范围、HTTP/2 协商、与 Xray / Mihomo XHTTP 服务端的互通，
  需要在 CI 生成 AAR / APK 后对接真实服务端复测。
- **SSE 不默认剥前缀**：下载体按 mihomo 做法原样透传，不解析 `data:` 帧。
  `text/event-stream` 主要是给 CDN / 中间盒抑制缓冲的标记；某个服务端是
  否真的用 SSE 事件行封装 payload，必须拿真实 Xray / mihomo 响应体确认，
  不能默认所有 body 都带 `data:` 前缀。
- 未知传输类型与不支持的模式会在拨号前返回明确错误，而不是静默落到未知传输。
- **stream-one 路径末尾斜杠（2026-12-08 真机复现，已修复）**：Xray 会把配置的
  path 归一化成带尾斜杠的形式（`config:/mubox/`），并对每个请求做路径校验。
  旧实现 stream-one（无 session id）发的是 `/mubox`，服务端 28 秒内拒了 200 次
  （`failed to validate path, request:/mubox, config:/mubox/`），连接从未到达
  VLESS，access.log 为空，客户端看到 HTTP 404。修复：`sessionURL` 在无 session
  id 且无 seq 时保留尾斜杠（`/mubox/`），与 Xray 自身客户端一致；packet-up /
  stream-up 因带 session id 本来就以 `/mubox/` 开头，不受影响。

## 内核补齐清单进度

1. ✅ 选项层 XHTTP options：path、host、mode、headers、上传分块大小、上传间隔、
   缓冲条数、填充、禁用 gRPC / SSE 头。
2. ✅ 客户端传输已按 packet-up / stream-up / stream-one / stream-down 补齐：
   EffectiveMode、三种拨号模型、deadline 接线、请求填充（gRPC / SSE / 填充）、
   packet-up 重写；与真实服务端的帧级兼容待联调验证。
3. ✅ V2Ray 传输客户端注册表接入 XHTTP；Android 客户端不编译服务端监听，服务端
   构造返回安全报错。
4. ✅ CI 检出内核后注入覆盖层，再执行 slim patch 与 `gomobile bind` 重新生成
   `libbox.aar`。
5. 🟡 选项序列化 / 帧格式单测与真实 Xray / Mihomo XHTTP 服务端兼容测试：Go 与
   Kotlin 单元测试已写在本轮（本地无 Go 1.26.11 / 无 Android SDK，未编译运行，
   需 CI 跑）；真实服务端兼容仍需 CI 产物与真机或测试服务端。

## 联调验证时应核查的事项

- CI 日志确认覆盖层文件已复制、`git apply` patch 无冲突、`gomobile bind` 成功产出
  `libbox.aar`。
- 用解析出的 XHTTP 节点启动内核，确认出站 `transport.type` 为 `xhttp` 且选项完整
  透传；拨号报错应能区分未知模式、网络不可达与服务端拒绝。
- 分别在 Wi-Fi、蜂窝、后台切网、空闲重连场景复测；在此之前不要把预览包用于 XHTTP
  节点的生产联网。

## 稳定性与抗封锁边界

XHTTP 本身不能保证永不被封锁。实际稳定性和隐蔽性取决于服务端域名、TLS/REALITY、
SNI、uTLS 指纹、HTTP/2 或 HTTP/3 选择、CDN/443 反代、节点 IP 质量以及连接重试与
故障切换。可优化方向包括：

- 使用 TLS 或 REALITY，避免明文 HTTP。
- SNI、Host、路径与前置伪装站点保持一致。
- 在 ISP 对 QUIC 不友好时，避免固定依赖 QUIC。
- 保留现有网络切换事件驱动、Failover 冷却/迟滞和后台降频机制。
- 升级后分别在 Wi-Fi、蜂窝、浏览器、视频 App、后台切网和空闲重连场景复测。

## 发布约束

该分支和对应产物仅作为预览验证。未经明确确认，不合并到 `main`，不创建 PR 合并，
不创建正式 Release。

## 蜂窝 5G 失败调查（2026-12-08 晚）

- 现象：同一份构建在 Wi-Fi 下完全正常，5G 下 stream-one 和 packet-up 都失败
  （connection reset by peer，服务器收不到任何连接）。
- 对照验证：AsteriskNG v1.5.4（Xray-core 26.11.9 官方实现）用同一 Frontier 节点
  在 5G 下 packet-up（88 次拨号）和 stream-one（114 次拨号、87 次代理分流）
  都能正常上网。服务器和运营商链路没问题，问题在 MuBox 的 overlay 实现。
- 代码对照结论：最可能的原因是 uTLS 分支差异——sing-box 用 metacubex/utls，
  Xray 用 refraction-networking/utls，同样 fp=chrome 但 ClientHello 字节可能
  不同；蜂窝 DPI 只能看到明文 ClientHello，认出来就 reset。XMUX 缺失已排除
  （只影响复用，失败发生在建连阶段）。另发现 MuBox 请求不带任何浏览器头，
  Xray 带全套 Chrome 头（User-Agent、Sec-Fetch-* 等）——这是真实差距，
  但头在加密层内，不太可能是 reset 的直接触发点。
- 本轮修复：`client.go` 的 `buildRequest` 增加 `applyDefaultBrowserHeaders`，
  按 Xray `TryDefaultHeadersWith("fetch")` 补默认浏览器头（User-Agent Chrome
  144、Accept-Language、Sec-CH-UA、Sec-Fetch-*、Priority、Cache-Control、
  Pragma、DNT），用户自带头不覆盖，下载的 Accept: text/event-stream 保留。
  测试已同步更新（`client_test.go` 增加 `TestBuildRequestBrowserHeaders`）。
  注意：这只是第一步；若 5G 下仍失败，剩余嫌疑就是 ClientHello，需动
  sing-box 底层的 uTLS，动静更大。

## packet-up 修复：sessionID 改为每次拨号现生成（2026-12-08 晚）

- 现象：浏览器头修复后 stream-one 在 5G 和 WiFi 下都通了，但 packet-up 在
  两边都一次连接都建不起来。WiFi 日志显示两个并发 DNS 查询（www.dmit.io
  的 A 记录和 HTTPS 记录）同时走 packet-up，随后出现
  `http2: client conn is closed` 和 `remote error: tls: bad record MAC`。
- 根因：`sessionID` 在 `NewClient` 里每个出站只生成一次，之后所有拨号
  共用同一个 ID。两个并发拨号落在服务端同一个 session 里，它们的 POST
  包按 seq 号混进同一个 uploadQueue，拼出来的字节流是两个握手的混合体，
  内层 TLS 收到垃圾就报 `tls: bad record MAC`。stream-one 不用 sessionID，
  所以不受影响。官方 Xray 是每次 `Dial` 都生成新 ID。
- 修复：`sessionID` 从 `Client` 结构体字段改为 `DialContext` 里每次现
  生成，通过参数往下传（`sessionURL`、`postPacket`、`openDownload`、
  `dialStreamUp`、`dialDownloadWithUpload` 均改为显式传 sessionID；
  packet-up 的 sender 用闭包绑定当次 ID）。stream-one 不变（无 ID）。
  测试新增 `TestNewSessionIDUniquePerDial`（两次拨号 ID 不同，
  stream-one 为空），`TestSessionURL` 同步改传参。
- 排除的嫌疑：packet-up 节点缺 `host`（overlay 无 host 时回退到 SNI，
  不致命）、packet POST 的 Content-Type、缺 GetBody、SSE 剥离、uTLS/DPI。

## 默认模式改为 auto（2026-12-08 晚，刘要求）

- 正式版里 XHTTP 节点没填模式时默认就是 auto，不再是空值靠各处兜底。
- 实现：`OutboundFixer.fix()` 的 XHTTP 归一化分支里，`mode` 为空或空白时
  补成 `"auto"`，显式填的模式不动。`fix()` 是存储和运行时配置的唯一归一
  化入口（`buildForRuntime` 也调它），所以导入的链接、YAML 和运行时都
  生效；内核的 EffectiveMode 对 `auto` 和空串行为一致（Reality 走
  stream-one，否则 packet-up）。
- 测试：`OutboundFixerTest.testFixPreservesXhttpModeAutoAndEmpty` 同步更新，
  空模式现在断言为 `"auto"`。
- 注意：节点详情页的模式下拉目前只有 auto / packet-up / stream-up 三项，
  没有 stream-one / stream-down；auto 已覆盖 Reality 走 stream-one 的情况，
  手动强制 stream-one 暂时选不到，如需补再改。

## 模式下拉补全手动选项（2026-12-08 晚，刘要求）

- 节点详情页的 XHTTP 模式下拉从 auto / packet-up / stream-up 三项补成五项：
  auto、stream-one、stream-up、packet-up、stream-down，可手动强制任一模式。
  默认仍是 auto（见上节）。

## 模式下拉精简为两档手动选项（2026-12-08 晚，刘要求）

- stream-up 未在真机验证、stream-down 无上行通道（VLESS 代理用不了），
  手动选择只留实际能用的两档：auto、stream-one、packet-up。

## stream-down 删除、stream-up 移出模式下拉（2026-12-10 凌晨，刘要求）

- stream-down 从 Go 代码和 UI 一起删除：`ModeStreamDown` 常量、`NewClient`
  的模式校验、`DialContext` 的默认分支、`dialDownloadWithUpload` 的
  `packetUp` 参数及无上行通道分支、`client_test.go` 的对应测试用例全部
  删除；显式配置 `stream-down` 现在报 `unsupported mode`。
- stream-up 只从节点详情页的模式下拉删除（用户不能手动选），`effectiveMode`
  里 auto + Reality + download-settings 走 stream-up 的逻辑保留，
  `dialStreamUp` 和 downloadSettings 相关代码不动。
