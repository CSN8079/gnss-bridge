# 线协议 v1

本文描述 GNSS流转 在手机（发送端）与平板（接收端）之间传输的报文。实现见 `app/src/main/java/io/github/csn8079/gnssbridge/proto/` 与 `session/`。

## 1. 约定

- 所有多字节整数都是**小端**。
- `u8/u16/u32/u64`、`i64`：无符号/有符号整数；`f32`：IEEE 754 单精度，按其 32 位原始位模式写入。
- `str`：`u16` 字节长度 + UTF-8 字节（无结尾符）。
- `bytes16`：`u16` 字节长度 + 原始字节。
- 每条消息解码后必须恰好读完（`expectEnd`），多余字节视为协议错误。

## 2. 帧

```
+------+------+---------+------+-----------+---------+-------------+
| 0xA7 | 0x47 | version | type | len (u16) | payload | crc32 (u32) |
+------+------+---------+------+-----------+---------+-------------+
  同步字        =1        见下    载荷长度     len 字节   小端
```

- `crc32`（标准 CRC-32）覆盖从 `version` 到 `payload` 末尾的全部字节。
- `type` 的低 7 位是消息类型，最高位（`0x80`）表示 **payload 已加密**（见第 3 节）。握手的前两帧（HELLO、CHALLENGE）是明文，其余全部加密。
- `len` 不超过 32 KiB。
- 读取方会跳过同步字之前的垃圾字节，因此在对方写了一半断线后仍可重新同步。

## 3. 加密

握手完成时双方各得到两个 256 位密钥（见第 5 节）：`c2s`（接收端 → 发送端）和 `s2c`（发送端 → 接收端）。每个方向单独使用 AES-256-GCM：

- 明文就是消息体；密文 + 16 字节认证标签一起放在 payload 里。
- 12 字节 nonce = 该方向的**帧计数器**（8 字节小端，从 0 开始每帧加 1）+ 4 个零字节。密钥每个会话都是新的，所以同一密钥下计数器不会重复。
- AAD 是该帧的消息类型字节（不含加密标志位）。
- 发送方的「加密 + 入队」在同一把锁里完成，保证计数器顺序与发送顺序一致。接收方必须按顺序解密，认证失败即断开会话。

## 4. 消息类型

| 类型 | 值 | 方向 | 加密 | 用途 |
|---|---|---|---|---|
| HELLO | `0x01` | 接收端 → 发送端 | 否 | 开始一个会话 |
| CHALLENGE | `0x02` | 发送端 → 接收端 | 否 | 发送端的临时公钥与随机数 |
| AUTH | `0x03` | 接收端 → 发送端 | 是 | 配对码证明 |
| WELCOME | `0x04` | 发送端 → 接收端 | 是 | 接受会话 |
| REJECT | `0x05` | 发送端 → 接收端 | 是 | 拒绝 |
| CONFIRM | `0x06` | 接收端 → 发送端 | 是 | 密钥确认，握手结束 |
| FIX | `0x10` | 发送端 → 接收端 | 是 | 一个定位点 |
| STATUS | `0x11` | 发送端 → 接收端 | 是 | 电量、卫星、链路状态 |
| NMEA | `0x12` | 发送端 → 接收端 | 是 | 一条 NMEA 0183 语句 |
| SATS | `0x13` | 发送端 → 接收端 | 是 | 卫星明细 |
| PING / PONG | `0x20` / `0x21` | 双向 | 是 | 保活与往返延迟测量 |
| BYE | `0x30` | 双向 | 是 | 主动下线通知；对方回一个 BYE 作为确认 |

## 5. 握手

```
接收端（平板）                                   发送端（手机）
   | -- HELLO(临时公钥, 令牌证明?) -------------->  |
   | <-- CHALLENGE(临时公钥, nonce, 发送端身份) ---  |  令牌证明有效?
   |                                            是:  |  WELCOME 携带发送端证明
   | <-- WELCOME(senderProof) -------------------  |
   | -- CONFIRM --------------------------------->  |
   |                                            否:  |  若正在暂停新配对 → REJECT(BUSY)
   | -- PING（每 5 秒，用户输码期间）------------->  |  <- PONG
   | -- AUTH(配对码证明) ------------------------>  |
   | <-- WELCOME(新令牌) 或 REJECT(BAD_PIN) ------  |  最多 5 次，之后 REJECT(TOO_MANY_ATTEMPTS)
   | -- CONFIRM --------------------------------->  |
   | <=========== 加密的定位数据流 =================> |
```

### 5.1 消息体

**HELLO**：`u8 version(=1)` · `str deviceId` · `str deviceName` · `bytes16 ephPub` · `u8 hasTokenProof` · 若为 1 则 `tokenProof[32]`。
其中从 `version` 到 `ephPub` 的那段字节记为 **helloCore**，会绑定进所有证明。

**CHALLENGE**：`bytes16 ephPub` · `nonce[16]` · `str senderId` · `str senderName` · `u8 paired`。

**AUTH**：`pinProof[32]`。

**WELCOME**：`str senderId` · `str senderName` · `u8 hasNewToken` · `u8 hasSenderProof` · 若 `hasNewToken=1` 则 `newToken[32]` · 若 `hasSenderProof=1` 则 `senderProof[32]`。两者恰好出现一个。

**REJECT**：`u8 reason` · `str message`。`reason`：1 = BAD_PIN，2 = BAD_TOKEN，3 = BUSY（暂停新配对等），4 = UNSUPPORTED_VERSION，5 = TOO_MANY_ATTEMPTS。

**CONFIRM**：空。

### 5.2 密钥推导

`ephPub` 是 X.509 编码（SubjectPublicKeyInfo）的 P-256 公钥，每次握手新生成。

```
shared      = ECDH(自己的临时私钥, 对方的临时公钥)          // 32 字节
transcript  = SHA-256(helloCore ‖ bytes16(发送端 ephPub) ‖ nonce)
ikm         = shared ‖ tokenProof                            // 未提供令牌证明时只有 shared
c2s         = HKDF-SHA256(ikm, salt = transcript, info = "gnssbridge/v1/c2s")
s2c         = HKDF-SHA256(ikm, salt = transcript, info = "gnssbridge/v1/s2c")

tokenProof  = HMAC-SHA256(令牌, SHA-256(helloCore))           // 接收端证明持有令牌
senderProof = HMAC-SHA256(令牌, transcript)                   // 发送端证明持有令牌
K_pin       = HKDF-SHA256(shared, salt = 空, info = "gnssbridge/v1/pin")
pinProof    = HMAC-SHA256(K_pin, 配对码的 UTF-8 字节)
```

- `tokenProof` 绑定了 helloCore，所以在别的会话里重放无效。
- `transcript` 作为 HKDF 的盐，使两个方向的密钥每个会话都不同；把 `tokenProof` 混入 IKM，使只会转发报文的中间人无法推导出流量密钥。
- `pinProof` 用 ECDH 秘密的派生密钥加密式地「锁定」配对码：抓到整个握手的人也无法离线穷举一百万个配对码。
- 双方都使用常量时间比较来校验证明。

### 5.3 已配对与未配对

- 接收端保存着某个发送端的令牌且发送端也还认这个令牌时，`challenge.paired = 1`：双方各出一个证明即可建立会话，不需要配对码。任何一方证明失败都会断开。
- 否则接收端进入配对：用户输入配对码后发送 AUTH。每条连接最多 5 次。
- 配对码若是扫码得到的，接收端会先核对 CHALLENGE 里的 `senderId` 是否就是二维码上的那一台；不是的话直接断开，不向用户要配对码。
- 输错的配对码会在发送端**跨连接累计**（`PinThrottle`）：10 分钟内累计 8 次即暂停新设备配对，暂停 1 分钟，之后每次翻倍，最长 30 分钟；安静一段时间后重新计数。暂停期间发来的 HELLO 会立即得到 `REJECT(BUSY)`，已配对设备不受影响。接收端在弹出输入框之前会先等一小会儿，看有没有这种即时拒绝。
- 用户输码期间，接收端每 5 秒发一个 PING，发送端在等待 AUTH 时也会回应 PONG。这样双方普通的「20 秒无数据即断开」看门狗照常工作：手机被停掉或走远时，平板的输入框自动收起；被遗弃的连接不会长期占用发送端的名额（最多 8 个）。

## 6. 数据消息

### FIX

| 偏移 | 类型 | 字段 | 说明 |
|---|---|---|---|
| 0 | u8 | source | 1 GPS，2 网络定位，3 融合，4 被动，5 其它 |
| 1 | u8 | flags | 可选字段位图，见下 |
| 2 | i64 | latE7 | 纬度 × 1e7 |
| 10 | i64 | lonE7 | 经度 × 1e7 |
| 18 | f32 | accuracyM | 水平精度（米） |
| 22 | i64 | timeUtcMs | 定位时刻，UTC 毫秒 |
| 30 | i64 | elapsedNs | 定位时刻，发送端的 `elapsedRealtimeNanos` |
| 38 | u16 | ageMs | 发送时这个定位点已经多旧 |
| 40 | u32 | sequence | 发送端每个来源单独递增的序号 |

`flags` 中置位的可选字段按下面的顺序**依次**跟在固定部分之后：

| 位 | 字段 | 类型 |
|---|---|---|
| 0 | altitudeM | f32 |
| 1 | speedMps | f32 |
| 2 | bearingDeg | f32 |
| 3 | verticalAccM | f32 |
| 4 | speedAccMps | f32 |
| 5 | bearingAccDeg | f32 |
| 6 | satellites | u8 |

### STATUS（20 字节）

`u8 batteryPct`（`0xFF` 表示未知）· `u8 charging` · `u8 satellitesVisible` · `u8 satellitesUsed` · `u32 timeToFirstFixMs` · `u64 uptimeMs` · `u8 locationEnabled` · `u16 fixRateHundredths`（定位频率，单位 0.01 Hz）。发送端每 2 秒发一次。

### NMEA

`str sentence`：一条不带行尾符的 NMEA 0183 语句。仅在发送端开启了「发送 NMEA 语句」时才有。

### SATS

`u8 count`，然后每颗卫星 16 字节：`u16 svid` · `u8 constellation`（与 `GnssStatus` 的常量一致）· `f32 cn0DbHz` · `f32 elevationDeg` · `f32 azimuthDeg` · `u8 flags`（位 0 用于定位，位 1 有星历，位 2 有历书）。

### 附带数据（注入定位的 extras）

接收端注入到系统里的每个 `Location`，除了通常的 `satellites`（用于定位的卫星数）之外，还在 `extras` 里带上以下键。平板上任何有定位权限的应用（例如 [GNSS状态](https://github.com/CSN8079/gnss-monitor)）都能从系统定位里直接读到，不必再向手机开一条连接。

| 键 | 类型 | 说明 |
|---|---|---|
| `gb.v` | int | 版本，目前为 1。读取方遇到不认识的版本，应忽略其余全部键 |
| `gb.rtt` | int | 接收端到手机的往返延迟，毫秒；未知时省略 |
| `gb.bat` | int | 手机电量百分比，`-1` 表示未知 |
| `gb.chg` | boolean | 手机是否在充电 |
| `gb.loc` | boolean | 手机的定位开关是否打开 |
| `gb.ttff` | long | 手机端首次定位用时，毫秒 |
| `gb.up` | long | 发送端已运行时长，毫秒 |
| `gb.suu` / `gb.suv` | int | 用于定位 / 可见的卫星数（来自 STATUS） |
| `gb.rate` | int | 手机的定位频率，单位 0.01 Hz |
| `gb.sv.id` `gb.sv.c` `gb.sv.cn0` `gb.sv.el` `gb.sv.az` `gb.sv.f` | int[] | 最近一份 SATS 的平行数组：编号、星座、C/N₀×100（dBHz）、仰角×100、方位角×100（度）、标志位（与 SATS 相同）。`Int.MIN_VALUE` 表示未知。超过 10 秒没有收到新的 SATS 时，这组数组不再附带 |
| `gb.nmea` | String[] | 自上一个注入的定位以来收到的 NMEA 语句（最多 120 条）。**必须用 `getStringArray` 读取**，`getStringArrayList` 对它会返回 null |

状态类的键在收到过 STATUS 之后才会出现；卫星数组为空时不附带。平滑增强产生的推算定位同样带有这些数据，所以定位频率高于 1 Hz 时，每个定位的 `extras` 都是一样的最新快照。

### PING / PONG

`u64 nonce`：发送方填自己的 `System.nanoTime()`，对方原样带回，用来测往返延迟。数据阶段由发送端每 2 秒发一次；配对期间由接收端发送。

### BYE

`str reason`：主动下线的原因（例如「用户停止」）。收到 BYE 的一方先回一个 BYE（原因为空）再关闭，这样双方都能干净地结束而不是读到连接重置。

## 7. UDP 自动发现

接收端在**与 TCP 相同的端口号**上广播请求，发送端单播应答。这两种报文不加密也不认证：它们只负责告诉接收端「这个地址上有一台手机」，之后的会话仍要走完整握手。

| 报文 | 格式 |
|---|---|
| 请求 | `"GNBD"` · `u8 version` · `str deviceId` |
| 应答 | `"GNBA"` · `u8 version` · `str senderId` · `str senderName` · `u16 tcpPort` |

请求发往 `255.255.255.255` 以及每个本地网络接口的广播地址；接收端最多等 1.2 秒，线路安静下来就提前结束。

## 8. 配对二维码

内容是一个 URI：

```
gnssbridge://pair?i=<发送端 id>&a=<主机:端口>&p=<6 位配对码>
```

接收端扫到后记住地址、把配对码交给下一次连接，并在需要时自动启动接收端。

## 9. 时间与限流参数

| 参数 | 值 | 位置 |
|---|---|---|
| TCP 连接超时 | 1.2 s | `ReceiverConnector` |
| socket 读超时（兜底） | 30 s | `ReceiverConnector` |
| 空闲看门狗 | 握手和配对期间 20 s；流建立之后 8 s（流中两端每 1–2 s 必有报文） | `WireSession` |
| 未验证候选地址的宽限 | 5 s | `ReceiverConnector` |
| 自动发现等待 | ≤ 1.2 s | `ReceiverConnector` |
| 重连退避 | 1 s 起，翻倍，上限 10 s；网络从无到有时立即重试并归零 | `ReceiverService`、`NetworkReturn` |
| 每条连接的配对码尝试 | 5 次 | `SenderSession` |
| 配对码节流 | 10 分钟内 8 次 → 暂停 1 分钟，逐次翻倍，上限 30 分钟 | `PinThrottle` |
| 配对期间心跳 | 5 s | `ReceiverSession` |
| 配对输入框超时 | 10 分钟 | `ReceiverService` |
| 拒绝后的停留 | 300 ms | `SenderSession` |
| 同时连接的接收端上限 | 8 个 | `SenderService` |
| 定位点最大年龄（超过则按此截断） | 60 s | `MockInjector` |

## 10. 版本

HELLO 里的 `version` 目前为 1。版本不一致时对方直接拒绝建立会话；消息类型和 `RejectReason` 的取值一经发布不再改动，新功能用新的类型值。
