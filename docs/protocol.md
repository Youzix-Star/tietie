# 贴贴数据链路协议 · TieTie Link v1

> 当前版本只做数据传输：两台 Android 手机通过 NFC 贴一下，双向交换各自的一段数据。
> 不联网、不用蓝牙、不用服务器。物理接触就是唯一信道。

## 1. 背景与边界

- Android 自 10 起移除了 Android Beam（SNEP/LLCP 点对点），普通 App 无法再用
  「两台手机直接碰一碰」的系统接口传数据。
- 本协议用公开 API 自己搭一条链路：
  - 手机 B（**Initiator**，主动方）：`NfcAdapter.enableReaderMode()` + `IsoDep` 读卡；
  - 手机 A（**Card**，被动方）：`HostApduService` 做 HCE，模拟一张 ISO-DEP 卡。
  - 读卡方通过 `IsoDep.transceive()` 发 APDU，卡片方在 `processCommandApdu()`
    里应答。一次贴贴内完成一个来回，所以双方数据可以在**同一次贴贴**里交换。
- 传输内容为任意字节；当前 App 层只传 UTF-8 文本，上限 16 KiB。
- 明文、无鉴权、无加密，仅适合近距离、可信场景。别传密码或密钥。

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

- **SELECT 即新会话**：卡片端每次 SELECT 都从干净状态开始，出站 payload 在此时快照。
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

## 7. 代码结构

包名 `io.github.youzixstar.tietie`：

```
protocol/
  Protocol.java        常量、CRC32、分块计数
  Apdus.java           APDU 编解码工具
  ProtocolException.java  （extends IOException，带 SW）
  CardSession.java     HCE 侧状态机（纯 Java，可单测）
  Initiator.java       读卡侧流程（纯 Java，可单测）
  (Android 层)
  NfcCardService.java  HostApduService，驱动 CardSession
  MainActivity.java    UI + reader mode，驱动 Initiator
  Store.java           文本/历史持久化
```

对外 API（Android 层依赖）：

```java
// 卡片侧：每次 SELECT 新建一个会话
CardSession session = new CardSession(outgoingBytes, listener);
byte[] response = session.process(commandApdu); // 含 SW

interface CardSession.Listener {
    default void onReceived(byte[] payload) {} // 收到并校验通过主动方数据
    default void onDelivered() {}             // 自己的数据已被完整取走
}

// 读卡侧：阻塞执行一次完整交换
public interface Initiator.Transport {
    byte[] transceive(byte[] commandApdu) throws IOException; // 返回 data+SW
}
byte[] remotePayload = new Initiator(transport).exchange(myBytes);
```

JVM 单测用假 Transport 直接驱动 `CardSession` 与 `Initiator` 回环，不依赖 Android。

## 8. 已知限制与后续

- 仅 Android；iPhone 不能作为卡片方。
- 屏幕需解锁、NFC 打开、App 在前台；手机要贴到 NFC 天线位置。
- 明文、无身份认证；后续可加分块签名 / 会话密钥。
- 大 payload 只能靠多块短 APDU；后续可尝试扩展 APDU 提速。
- v0.1 只做数据链路。下一步是在这条链路上做 gossip：动态、名片、传递路径，
  也就是「贴贴网」。
