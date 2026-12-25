# NekoShare 数据链路协议 · TieTie Link v1

> 两台 Android 手机通过 NFC 贴一下，双向交换各自的数据。
> 不联网、不用蓝牙、不用服务器。物理接触就是唯一信道。

本文档分两层：

1. **链路层（TieTie Link v1）**：单次贴贴里每个方向交换一个不超过 65535 字节的 opaque payload。
2. **应用层（TTE1 信封）**：每个 payload 里装一个信封，承载文字、文件分片、热点邀请或空负载，并携带文件传输确认（ACK）。

## 1. 背景与边界

- Android 自 10 起移除了 Android Beam（SNEP/LLCP 点对点），普通 App 无法再用
  「两台手机直接碰一碰」的系统接口传数据。
- 本协议用公开 API 自己搭一条链路：
  - 手机 B（**Initiator**，主动方）：`NfcAdapter.enableReaderMode()` + `IsoDep` 读卡；
  - 手机 A（**Card**，被动方）：`HostApduService` 做 HCE，模拟一张 ISO-DEP 卡。
  - 读卡方通过 `IsoDep.transceive()` 发 APDU，卡片方在 `processCommandApdu()`
    里应答。一次贴贴内完成一个来回，所以双方数据可以在**同一次贴贴**里交换。
- 链路层传输内容为任意字节；应用层（v0.2.0）用 TTE1 信封承载：
  - 文字消息（UTF-8，App 限制 ≤ 16 KiB）；
  - 文件分片（每片 ≤ 63 KiB，不限单文件大小，多贴续传）；
  - 空负载 + 文件进度确认（ACK）；
  - 热点邀请（kind=3，「一碰搭热点」传递本地热点 SSID / 密码 / 端口，不写接收历史）。
- 指纹兼容：对端发来的 payload 不以 `TTE1` 魔数开头时，按 v0.1 旧版纯文本对端处理
  （整段 payload 作为 UTF-8 文字接收）。以 `TTE1` 开头但解码失败的 payload 会被丢弃，不落库。
- 明文、无鉴权、无加密，仅适合近距离、可信场景。

## 2. 链路参数

| 项目 | 值 |
| --- | --- |
| NFC 技术 | NFC-A / ISO-DEP |
| AID | `F0544945544945`（`F0` + ASCII `TIETIE`） |
| APDU 类型 | 短 APDU（无扩展长度、无链式） |
| 命令格式 | `CLA INS P1 P2 Lc [data]`，Lc ≤ 240 |
| 应答格式 | `[data] SW1 SW2` |
| CLA | `0x80`（SELECT 用标准 `0x00`） |
| 最大 payload | 65535 字节 |
| 分块大小 | 240 字节 |
| 校验 | CRC32（IEEE 802.3，`java.util.zip.CRC32`） |

长度与 CRC 均按 **big-endian** 存放 4 字节；CRC 按 32 位无符号数比较。

## 3. Payload 与分块

- 每个方向各有一个 payload，长度 `0..65535`。
- 分块：`chunk[i] = payload[i*240 .. min((i+1)*240, len))`；块数
  `ceil(len / 240)`；空 payload 为 0 块。
- 第 0 块序号为 0，序号用 16 位大端放在 P1P2 中；最大块数为 274。
- 每方向独立计算 CRC32；空 payload 的 CRC 为 0。

## 4. 一次贴贴的流程

```
Initiator（读卡方）                           Card（被贴方，HCE）
      │                                              │
      │── SELECT AID ───────────────────────────────▶│
      │◀───────────────────────────────────── 9000 ──│
      │── BEGIN [myLen:4][myCrc:4] ─────────────────▶│
      │◀────────────── 9000 + [yourLen:4][yourCrc:4] │
      │── DATA seq=0,1,...（我的 payload 分块）─────▶│  每块回 9000
      │── END ──────────────────────────────────────▶│
      │◀───────────────── 9000（卡片校验并收下我的数据）│
      │── PULL seq=0,1,...（取对方的 payload）──────▶│
      │◀──────────────────── 9000 + chunk（每块）──── │
      │── BYE ──────────────────────────────────────▶│
      │◀───────────────────────────────────── 9000 ──│  卡片记「已送达」
```

- **SELECT 即新会话**：卡片端每次 SELECT 都从干净状态开始，出站 payload（一个 TTE1 信封）
  在此时快照。
- `BEGIN` 同时告知对方「我的长度和 CRC」，并从对方应答里得到对方的长度和 CRC。
- 主动方先把自己的数据推完（`DATA*` → `END`），再把自己的数据取回（`PULL*`）。
- `END` 通过后，卡片才提交收到的数据；主动方全部 `PULL` 完并校验长度与 CRC 后才算收到。
- 主动方校验失败时直接中止，不发 `BYE`。
- 卡片收到 `BYE` 且自己的所有块都被取过，才标记「已送达」（`Listener.onDelivered`）。
- 中途断开（手抖、贴歪）时本次会话作废，从 `SELECT` 重新来即可。
- `PULL` 是幂等的：同一个 seq 可重复请求；`DATA` 不是（必须严格递增）。

## 5. APDU 命令

| INS | 名称 | P1P2 | 请求数据 | 应答数据 | 卡片状态 |
| --- | --- | --- | --- | --- | --- |
| `A4` | SELECT | `04 00` | AID（7 字节） | 无 | 任意 → IDLE |
| `10` | BEGIN | `00 00` | 8 字节：myLen, myCrc | 8 字节：yourLen, yourCrc | IDLE → RECEIVING |
| `11` | DATA | seq（16 位大端） | 1..240 字节块 | 无 | RECEIVING |
| `12` | END | `00 00` | 无 | 无 | RECEIVING → SERVING |
| `13` | PULL | seq（16 位大端） | 无 | 1..240 字节块 | SERVING |
| `14` | BYE | `00 00` | 无 | 无 | SERVING → IDLE（全部取完后） |

说明：

- SELECT 是标准 APDU：`00 A4 04 00 07 F0 54 49 45 54 49 45`。
- `BEGIN` 时校验 `myLen ≤ 65535`；超过返回 `6F05`。
- `DATA` 必须 seq 从 0 连续递增；若 `已有字节数 + 本块长度 > 期望长度` 返回 `6F03`；
  空块返回 `6F03`。
- `END` 校验收到的总长度与 CRC；不匹配时进入 `FAILED`。
- `PULL` 的 seq 越界返回 `6F02`；只允许在 SERVING 状态。
- `BYE` 只允许在 SERVING 且所有出站块都被 PULL 过之后；否则返回 `6F01`。
- 任何命令（除 SELECT）在 `FAILED` 状态下都返回 `6F01`。
- 未知 INS 或错误 CLA 返回 `6F06`；畸形 APDU 返回 `6F00`。

### 状态机（卡片）

```
IDLE ──BEGIN──▶ RECEIVING ──END(OK)──▶ SERVING ──BYE──▶ IDLE
  ▲                 │                      │
  │                 └─END(校验失败)──▶ FAILED
  └───────────────── SELECT（任意状态）──────────────────┘
```

## 6. 状态字

| SW | 含义 |
| --- | --- |
| `9000` | 成功 |
| `6F00` | 通用错误（APDU 畸形） |
| `6F01` | 状态不对（BAD_STATE） |
| `6F02` | 序号不对（BAD_SEQUENCE） |
| `6F03` | 长度不对（BAD_LENGTH） |
| `6F04` | CRC 不对（BAD_CRC） |
| `6F05` | payload 超过 65535 字节 |
| `6F06` | 未知命令 / AID 不对（UNSUPPORTED） |

## 7. 应用层信封 TTE1（v0.2.0）

链路层只认 opaque 字节；`Store` 在每个方向把内容编码成一个 TTE1 信封再交给链路层。
一次贴贴每个方向恰好一个信封。

### 7.1 信封格式（big-endian）

```
偏移      长度   内容
0..3      4      魔数 "TTE1"（54 54 45 31）
4         1      kind：0 NONE / 1 TEXT / 2 FILE / 3 HOTSPOT
5         1      version = 1
6..13     8      ack.transferId（int64）
14..21    8      ack.offset（int64，≥ 0）
22..      ...    kind 对应的 body
```

- `TEXT`（kind=1）：body 为 UTF-8 文本字节；App 限制文本 ≤ 16 KiB，加上 22 字节头部
  必须 ≤ 65535。
- `NONE`（kind=0）：body 为空；通常用于「只回 ACK，不带内容」。
- `FILE`（kind=2）：body 为：

```
偏移（相对 body） 长度      内容
0..7              8         transferId（int64）
8..15             8         totalSize（int64，> 0）
16..23            8         offset（int64，≥ 0 且 ≤ totalSize）
24..25            2         nameLen（uint16，1..255）
26..26+nameLen    nameLen   文件名 UTF-8 字节
之后              剩余       分片数据（1..65232 字节）
```

- `HOTSPOT`（kind=3）：热点邀请 body 为 7 字节定长头 + 4 段变长 UTF-8 字段：

```
偏移（相对 body） 长度      内容
0                 1         ssidLen（1..64）
1                 1         pskLen（0..63；WPA2/WPA3 需 ≥ 8）
2                 1         security：0 OPEN / 1 WPA2 / 2 WPA3
3..4              2         HTTP 端口 port（uint16，1..65535）
5                 1         hostNameLen（0..64）
6                 1         ipHintLen（0..45）
7..               ...       依次为 ssid、passphrase、hostName、hostIpHint 的 UTF-8 字节
```

`kind=3` 沿用信封 `version = 1`；旧版本客户端遇到未知 `kind` 时 `decodeOrNull` 返回 null，会安全丢弃而
不会写入文字历史。读取方在「一碰搭热点 → 连热点」模式下发送 `NONE` 探测信封（不携带本机出件内容、
不推进文件进度），被贴方处于热点开启状态时用热点邀请信封替代普通出站信封。

编码时会校验：`totalSize > 0`、`offset + data.size ≤ totalSize`、分片非空且
≤ 65232 字节、文件名非空且 ≤ 255 字节、整个信封 ≤ 65535 字节；不满足则抛异常
（调用方回退为 NONE 信封）。解码失败（长度、版本、kind、边界不合法）返回 null：
以 `TTE1` 开头但解码失败的 payload 直接忽略，不以 `TTE1` 开头的 payload 视为旧版明文文本。

### 7.2 文件传输与 ACK 续传

每个信封的 `ack` 字段表示「我已经写入对方当前文件传输的多少字节」：

- 本机收到文件分片时，`FileAssembler` 把分片按 `offset` 写入
  `files/incoming/part-<transferId>.bin`，进度写入 `files/incoming/state.properties`。
- 下一次贴贴构建出站信封时（`Store.beginOutgoingSession`），读取当前未完成（或刚完成）
  的接收状态，把 `(incoming.transferId, incoming.receivedOffset)` 填进 `ack`。
- 对方收到信封后，先看 `ack`：若 `ack.transferId` 匹配它当前正在发送的文件，且
  `ack.offset` 小于它这一贴开始时的发送偏移，就把发送进度回退到 `ack.offset`，并取消
  本次送达后的推进。随后再处理信封里的 TEXT / FILE 内容。
- 贴贴成功送达（主动方 BYE 成功，或卡片端 `onDelivered`）后，发送方把发送进度推进
  本次分片长度。默认一贴推进一片 63 KiB，可在右上角菜单中调整为 1–63 KiB。
- 因此：
  - 正常情况每次贴贴双向各推进一个分片（默认 63 KiB）；
  - 丢片、半路断开、分片顺序不对时，下一贴的 `ack` 会把发送进度拉回正确位置重发；
  - 全部收完（`receivedOffset == totalSize`）后，分片被重命名 / 复制到
    `files/received/<唯一文件名>`，并记录到「最近收到」。

文件接收状态机（`FileAssembler.receive` 返回值）：

| 事件 | 含义 |
| --- | --- |
| `STARTED` | 新传输的第一个分片（offset 必须为 0）已写入 |
| `PROGRESS` | 后续分片连续写入，进度增加 |
| `COMPLETED` | 写满 `totalSize`，已落盘并生成历史记录 |
| `DUPLICATE` | 已收过的偏移 / 已完成传输的重复分片，忽略且不破坏文件 |
| `GAP` | 分片偏移大于当前进度（或新传输首片 offset ≠ 0），要求从缺口重发 |
| `REJECTED` | `totalSize` 不一致、越界或写盘失败；不改变已有进度 |

### 7.3 文件名与大小限制

- 文件名清洗（`FileNames.sanitize`）：取最后一段路径、去掉控制字符、把
  `<>:"|?*` 替换为 `_`、去掉结尾的 `.` 与空格、UTF-8 截断到 200 字节，空则回退 `file`。
- 重名时不覆盖已有文件，改为 `name (1).ext`、`name (2).ext` 等。
- App 限制：禁止空文件，不限制单文件大小；单次分片 1–63 KiB（上限由 65535 字节信封决定）。
- 收到的文件保存在应用私有 `files/received/`，通过 `FileProvider`（`${applicationId}.files`）
  临时授予读权限供「打开 / 分享」。

## 8. 代码结构

包名 `io.github.youzixstar.tietie`：

```
protocol/
  Protocol.kt           常量、CRC32、分块计数
  Apdus.kt              APDU 编解码工具
  ProtocolException.kt  （extends IOException，带 SW）
  CardSession.kt        HCE 侧状态机（纯 Kotlin，可单测）
  Initiator.kt          读卡侧流程（纯 Kotlin，可单测）
  TransferEnvelope.kt   TTE1 应用信封编解码
  FileAssembler.kt      接收文件组装、续传与落盘（纯 JVM）
  FileNames.kt          UTF-8 截断与文件名清洗
(Android 层)
  NfcCardService.kt     HostApduService，驱动 CardSession
  MainActivity.kt       Compose 宿主、reader mode、文件选择、打开 / 分享
  Store.kt             出站内容、历史、文件发送进度与 TTE1 收发
  TieTieUiState.kt      界面状态
  Formatters.kt         字节数 / 时间格式化
ui/
  TieTieTheme.kt        Miuix 主题
  TieTieScreen.kt       Miuix OS4 glass 界面
```

对外 API（Android 层依赖）：

```kotlin
// 卡片侧：每次 SELECT 新建一个会话
val session = CardSession(outgoingBytes, listener)
val response: ByteArray = session.process(commandApdu) // 含 SW

interface CardSession.Listener {
    fun onReceived(payload: ByteArray) {} // 收到并校验通过主动方数据
    fun onDelivered() {}                  // 自己的数据已被完整取走
}

// 读卡侧：阻塞执行一次完整交换
fun interface Initiator.Transport {
    @Throws(IOException::class)
    fun transceive(commandApdu: ByteArray): ByteArray // 返回 data+SW
}
val remotePayload: ByteArray = Initiator(transport).exchange(myBytes)

// 应用层
val outgoing = store.beginOutgoingSession()            // 快照本贴出站信封 + 记账
val received = Initiator { iso.transceive(it) }.exchange(outgoing.bytes)
val summary = store.receiveFromPeer(outgoing, received) // 对账 ACK 并处理内容
store.completeOutgoingSession(outgoing)                 // 送达后推进发送进度
```

JVM 单测用假 Transport 直接驱动 `CardSession` 与 `Initiator` 回环，不依赖 Android；
另有 `TransferEnvelopeTest`、`FileAssemblerTest`、`TextAndNamesTest` 覆盖信封、文件组装与命名。

## 9. 已知限制与后续

- 仅 Android；iPhone 不能作为卡片方。
- 屏幕需解锁、NFC 打开、App 在前台；手机要贴到 NFC 天线位置。
- 明文、无身份认证；后续可加分块签名 / 会话密钥。
- 大 payload 只能靠多块短 APDU；后续可尝试扩展 APDU 提速。
- 文件传输一次贴贴每方向只推进一片（默认 63 KiB），属于为稳定与简单做的取舍。
- 下一步是在这条链路上做 gossip：动态、名片、传递路径，也就是「贴贴网」。
