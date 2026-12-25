---
title: 互传联盟（MTA）
---

# 互传联盟（MTA）

底栏的「互传」尝试与小米、Redmi、OPPO、一加、realme、vivo、荣耀等手机内置的「互传」互通。协议层是独立实现的 MTA / CatShare v1，不走华为分享：用 BLE 发现设备、GATT 交换连接信息、Wi-Fi Direct 直连，再用 WSS 控制与 HTTPS 传输文件和文字。

> [!WARNING]
> 这一栏仍是**实验性实现**，尚未在各大厂商真机上完整联调。不同 ROM 对 BLE 广播、GATT 与 Wi-Fi Direct 建组的行为可能有差异；失败时欢迎把应用内日志反馈给开发者。

## 协议层做了什么

- **BLE 发现**：主广播携带主服务 UUID 与 6 字节 ASCII 设备 ID 前 6 位；扫描响应携带 27 字节名字帧（设备 ID 后 10 位 + 最长 15 字节 UTF-8 名称）。设备名过长会按 UTF-8 截断。
- **GATT 交换**：服务 `00009955-…`，读 `CHAR_STATUS` 得到 `DeviceInfo`，写 `CHAR_P2P` 下发 `P2pInfo`（热点 SSID / PSK / MAC / 端口 / 频率等）。支持分段写。
- **可选凭据加密**：对方 `DeviceInfo.key` 非空时，用临时 P-256 ECDH 生成共享密钥，再以 AES-CTR（固定 IV）加密 `ssid / psk / mac` 并附上己方临时公钥；对方用同一方式解密。
- **Wi-Fi Direct**：发送方建组并拿到热点信息；接收方优先用 `WifiNetworkSpecifier` 绑定网络，失败或超时回退 `WifiP2pManager`。
- **控制与文件**：`/websocket` 上做 `versionNegotiation`、`sendRequest`、`status`（type=1 收齐 / 2 未收齐 / 3 终止并带原因）；`/download?taskId=…` 以 HTTP chunked 返回 ZIP_STORED 容器，条目名为 `序号/文件名`。文字分享走 `catShareText`，不下载文件。

## 发送（NekoShare → 系统互传）

1. 进入「互传」页并授予蓝牙、附近 Wi-Fi 设备等权限。
2. 在「发送」页扫描附近设备，在列表中选择目标（同一局域网下蓝牙可见，设备名可能被截断）。
3. 准备文字或文件，按底部的「发送」。
4. NekoShare 会读取对方 GATT 信息、建 Wi-Fi Direct 组并把凭据写回；对方接受连接后，NekoShare 开启 HTTPS / WSS 服务等待下载。
5. 传输完成后按 `status` 回报判定成功、未收齐或对方拒绝 / 中断 / 超时（`no response`）。

## 接收（系统互传 → NekoShare）

1. 在「接收」页点底部按钮开始：启动 BLE 广播与 GATT 服务端，等待附近开启互传的设备发现。
2. 在对方的系统「互传」里选择这台 NekoShare 设备；NekoShare 收到 `P2pInfo` 后加入对方热点。
3. 通过 WSS 收到 `sendRequest` 后开始下载 ZIP，解包时按文件名落盘并去重；文字直接写入「最近收到」。
4. 收齐后回报 `status` type=1；取消或离开页面会以 `user interrupt` 通知对方；对方拒绝则为 `user refuse`。

## 权限

| 权限 | 用途 |
| --- | --- |
| `BLUETOOTH_SCAN` / `BLUETOOTH_CONNECT` / `BLUETOOTH_ADVERTISE`（Android 12+） | 扫描、连接与广播 BLE |
| `NEARBY_WIFI_DEVICES`（Android 13+）或 `ACCESS_FINE_LOCATION`（旧系统） | Wi-Fi Direct 建组与入组 |
| `ACCESS_LOCAL_NETWORK`（Android 17+） | 访问本地 HTTPS / WSS 服务 |
| 蓝牙 / 蓝牙管理（Android 11 及以下） | 旧系统兼容 |

权限在进入互传页或点击开始时申请；被拒后需要到系统设置里重新授予。

## 常见问题

| 现象 | 可能原因 |
| --- | --- |
| 对方互传列表里看不到 NekoShare | 确认双方蓝牙与 Wi-Fi 已开、系统「互传」已打开并允许被发现、NekoShare 在接收页且保持前台 |
| 连接后马上断开 | 部分 ROM 的 Wi-Fi Direct 需要确认弹窗，或 P2P 组被系统回收；重试并查看日志 |
| 对方能看到但 sendRequest 被拒 | 对方点了拒绝，或在文件未收齐时中断；会收到对应的 `status` reason |
| 设备名显示不全 | 名字帧只有 15 字节 UTF-8，超出会被截断 |
| 传文字没有文件下载 | `catShareText` 会直接写入文本，不发起文件下载，这是预期行为 |

遇到问题时，可在「关于 → 诊断日志」里复制日志（含连接与状态回报），便于定位是 BLE、GATT、Wi-Fi Direct 还是 WSS 阶段的问题。
