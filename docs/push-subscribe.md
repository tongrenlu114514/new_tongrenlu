# 订阅更新（新专辑发布 → 服务器酱推送）

同人录的「订阅更新」功能：访客留下**他自己的服务器酱 SendKey**，新专辑发布时我们直接推一条到他的设备；
维护者自己也会收到一条推送。

## 组成

| 模块 | 内容 |
| --- | --- |
| dao | `m_subscriber` 实体 / Mapper / `SubscriberService`、`SubscriberKeyCipher`（AES-GCM 存储加密）、`RsaKeyProtector`（RSA 传输加密）、`SubscriptionNotifier`、`ServerChanClient`、`PublishEventCollector`、`FoliaConfig`（推送里的播放器地址） |
| web | 公开订阅接口 `ApiSubscriptionController` + 首页订阅区块（含本地 vendor 的 `forge.min.js`） |
| tool | 汇总发送任务 `SubscriptionDigestJob` + 发布事件挂点（`HomeMusicService`） |
| sql | `sql/20261214/m_subscriber.sql`（需手工执行） |

## 流程

1. 访客在首页填自己的服务器酱 SendKey → `POST /api/subscribe`；
2. 服务端落一条**待确认**记录（`status='0'`），并**立刻推一条带确认链接的消息**
   （**双确认**，防止公开接口被当成「往任意 key 推消息」的后门）；
3. 访客点推送里的链接 → `GET /api/subscribe/confirm?token=...` → `status='1'`，订阅生效；
4. 新专辑发布（`publish_flg` 由非 1 变 1）→ 事件进内存缓冲；
5. `SubscriptionDigestJob`（默认每 10 分钟）把缓冲里的专辑汇总成**一条推送**发给每位订阅者，
   维护者自己也收一条；推送正文里每张专辑都带一个 **Folia 播放器深链**（点专辑名直接听）；
6. 每条通知推送里都带**退订链接**（`GET /api/subscribe/unsubscribe?token=...`），一键退订。

### 什么算「新专辑发布」

只认**真正的首次发布**：

- 后台审核发布（`/api/admin/update-album`）：此前没发布过才算；
- 每日歌单导入（`saveCloudMusicAlbum`）：库里没有这张专辑、或它此前没发布过才算。

每日导入会反复重导同一批专辑，**已发布过的不会重复通知**，否则订阅者天天收到同一批专辑。

## 推送正文里的链接

一条汇总推送里有三类链接，全部是绝对地址（手机点开即用）：

| 链接 | 指向 | 地址 |
| --- | --- | --- |
| 专辑名 | **Folia 播放器深链**，点开直接落到那张专辑 | `http://121.37.183.44/folia/?album=<站内专辑ID>` |
| 进入音乐库 | 站内音乐库列表 | `{SITE_BASE_URL}/album.html` |
| 退订 | 本站退订接口（每人一个令牌） | `{SITE_BASE_URL}/api/subscribe/unsubscribe?token=…` |

专辑深链里的 `album` 用的是**站内专辑 ID**（`m_article.id`），不是网易云的专辑 ID——
和前端 `folia-player.js`、后端 `/api/music/folia-album-url` 用的是同一个 ID 口径。
地址由 `FOLIA_BASE_URL`（Spring 里是 `folia.base-url`）决定，**web 与 tool 用同一份配置**，
末尾斜杠可有可无，拼出来都一样（`.../folia/?album=1`）。

> 只有站内专辑 ID 缺失（理论上不会发生）时才退回网易云专辑页。

## 订阅者 SendKey 怎么存

访客的 SendKey 就是他的凭证（谁拿到谁就能往他设备上推消息），所以：

| 字段 | 内容 |
| --- | --- |
| `key_hash` | SendKey 的 SHA-256 指纹，**唯一键**，用来做「重复订阅幂等」（密文每次都不一样，不能当唯一键） |
| `key_cipher` | AES-GCM 密文（`base64(iv ‖ 密文 ‖ tag)`），密钥由 `SUBSCRIBER_KEY_SECRET` 派生 |
| `key_mask` | 掩码后的 key（`sctp12***QrSt`），只用于展示与日志 |
| `key_uid` | key 里的账号 uid（`sctp<uid>t…` / `scx-<uid>-…`），方便排障 |

**没配 `SUBSCRIBER_KEY_SECRET`（或少于 16 位）时，订阅接口直接拒绝**——不会退化成明文存储。

## SendKey 的传输加密（RSA）

站点现在是**纯 HTTP**（HTTPS 不通），SendKey 如果明文提交，在链路上就是裸奔。
所以前后端这一段用 RSA 走一遍：

```
浏览器 ──RSA-OAEP(服务端公钥)──> 密文 ──HTTP──> 服务端 ──RSA(私钥)──> 明文 SendKey ──AES-GCM──> 库
```

- **浏览器**先 `GET /api/subscribe/config` 拿到公钥与算法，用 RSA-OAEP（SHA-256 / MGF1-SHA-256）
  加密 SendKey，再 `POST /api/subscribe` 提交密文；
- **服务端**用私钥解出明文，再照常走「格式校验 → 确认推送 → AES-GCM 加密落库」；
- 私钥只从环境变量或文件读，**绝不进仓库**；公钥由服务端从私钥推导后下发；
- 解密失败一律返回**同一个**错误（不区分填充错误与密钥错误），避免做成 padding oracle。

### 为什么前端不用 crypto.subtle

`window.crypto.subtle` 只在**安全上下文**（HTTPS 或 localhost）里才暴露，本站是 HTTP，
所以前端用**纯 JS** 的 RSA 实现：`components/subscribe/vendor/forge.min.js`（本地随站点分发，
不联网）。首次提交时才按需加载，不拖慢首页。

### 前端是 fail-closed 的

拿不到公钥（`/api/subscribe/config` 没返回 `rsa=true`）时，浏览器**直接拒绝提交**并提示
「订阅服务未启用加密，已阻止提交」——**绝不会退回到明文提交**。
服务端在没配私钥时也会拒绝解密后的请求（返回 400），两边都关着明文的口子。

### RSA 保护不了什么

RSA 解决的是**传输途中被看见**的问题，它不提供请求方身份认证，也不防重放
（攻击者截获密文可以原样重放）。根治还是要给站点上 HTTPS；在上 HTTPS 之前，
这层 RSA 能保证 SendKey 不被中间人直接读走。

## 部署

### 1. 建表

```bash
mysql -h 121.37.183.44 -u <user> -p tongrenlu < sql/20261214/m_subscriber.sql
```

### 2. 环境变量（web 与 tool 都要配）

| 变量 | 说明 | 默认 |
| --- | --- | --- |
| `PUSH_ENABLED` | 订阅功能总开关（订阅、确认、通知都受它控制） | `true`（web 与 tool 都是） |
| `SITE_BASE_URL` | 站点对外地址（推送里的链接必须是绝对地址） | `http://121.37.183.44/tongrenlu` |
| `PUSH_SITE_NAME` | 站点名 —— ⚠️ **当前不生效**，见下方说明 | 空（配了也不影响推送内容） |
| `PUSH_MAX_ALBUMS` | 单条通知最多列出几张专辑 | `30` |
| `FOLIA_BASE_URL` | Folia 播放器地址（推送里的专辑链接 = `{base}/?album={站内专辑ID}`） | `http://121.37.183.44/folia/` |
| `SUBSCRIBER_KEY_SECRET` | **订阅者 SendKey 的加密密钥**（至少 16 位） | 空（未配置＝订阅接口拒绝） |
| `SERVERCHAN_ENABLED` | 是否给维护者自己推一条 | web `false` / tool `true` |
| `SERVERCHAN_SENDKEY` | 维护者自己的 SendKey（**只走环境变量，不入库**） | 空 |
| `SERVERCHAN_ENDPOINT` | 推送端点（见下） | `https://11656.max.ft07.com` |
| `PUSH_DIGEST_INTERVAL_MS` | 汇总发送周期（毫秒，tool 模块） | `600000` |
| `SUBSCRIBER_RSA_KEY_FILE` | **web 模块专用**：RSA 私钥文件路径（传输加密） | 空（未配置＝前端拒绝提交） |
| `SUBSCRIBER_RSA_PRIVATE_KEY` | RSA 私钥内联 PEM（`\n` 表示换行），一般用文件方式 | 空 |

> ⚠️ **`PUSH_SITE_NAME` 目前是空跑配置**：推送标题里的站点名是**写死在代码里**的
> （`SubscriptionNotifier` 里固定为「[东方同人录] 请确认订阅新专辑通知」「[东方同人录] 新增 N 张专辑」），
> `PushProperties` 里根本没有 `siteName` 字段，`app.push.site-name` 也没有任何代码读取它。
> 所以配这个变量**不会**让标题变成「[自定义站名] …」，标题恒为「[东方同人录] …」；
> 真要改标题得改 `SubscriptionNotifier`（本轮只对齐文档，未改代码）。

> `SUBSCRIBER_KEY_SECRET` **一旦定下就不能随便改**：换了密钥，库里已存的密文解不开（订阅会推不出去）。
> **web 与 tool 必须配置同一个值**：web 用它加密访客的 key 落库，tool 用它解密后推送。
> 值本身随便设（≥16 位即可，系统会取 SHA-256 派生 AES 密钥），但别丢。

### 3. 生成 RSA 密钥对（传输加密）

```bash
openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out subscriber-rsa-private.pem
openssl rsa -in subscriber-rsa-private.pem -pubout -out subscriber-rsa-public.pem
```

把 `subscriber-rsa-private.pem` 放到服务器上（**别放进仓库**），然后给 web 模块配：

```bash
SUBSCRIBER_RSA_KEY_FILE=/etc/tongrenlu/subscriber-rsa-private.pem
```

公钥不用手工配——服务端会从私钥推导出来，通过 `/api/subscribe/config` 下发给浏览器。
换密钥对时把新私钥文件换上去重启 web 即可，已订阅者的记录不受影响（库里存的是 AES-GCM 密文，
用的是 `SUBSCRIBER_KEY_SECRET`）。

### 4. 服务器酱 Key 两代都支持

| Key 格式 | 走哪个接口 |
| --- | --- |
| `sctp<uid>t...`（Server酱³） | `https://<uid>.push.ft07.com/send/<key>.send`（表单 `text`/`desp`） |
| `scx-<uid>-...`（Server酱 Max） | `https://<uid>.max.ft07.com/v1/send`，请求头 `Authorization: Bearer <key>`（JSON `title`/`desp`） |

本项目默认端点是 **`https://11656.max.ft07.com`**（Server酱 Max 专属地址），实际发送地址为
`https://11656.max.ft07.com/v1/send`。

迁移到 Max 时**只换环境变量里的 Key**，代码不用动。开启「旧 Key 接管」后，**Server酱³ 的旧 Key
（`sctp…`）也能直接用在这个 Max 地址上**（已实测：服务端受理并返回 pushid）。

自定义端点会按域名自动选接口风格：`*.max.ft07.com` 走 Max（自动补 `/v1/send`），
`*.push.ft07.com` 走 SC3（自动补 `/send/<key>.send`），其它域名按 SC3 表单方式发。
`SERVERCHAN_ENDPOINT=` 显式置空则按 SendKey 格式自动推导。

> 注意两代返回体形状不同：SC3 返回 `{"code":0,"message":"SUCCESS"}`，Max 返回
> `{"pushid":"...","message_id":"..."}`（**没有 code 字段**）。代码两种都认，别只判 `code==0`。

## 接口

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/subscribe/config` | 取加密参数（公钥 + 算法），浏览器提交前先要它 |
| POST | `/api/subscribe` | 提交订阅（body: `{"sendKey":"<RSA 密文(base64)>"}`） |
| GET | `/api/subscribe/confirm?token=...` | 确认订阅，返回 HTML 页面 |
| GET | `/api/subscribe/unsubscribe?token=...` | 退订，返回 HTML 页面 |
| GET | `/api/subscribe/status?token=...` | 按令牌查订阅状态 |

公开接口做了三层防护：SendKey 格式校验、单 IP 限流（提交每小时 10 次、状态查询每小时 60 次，
固定窗口）、推送能力未就绪时直接拒绝（不制造「订阅成功却永远收不到」的假象）。

## 部署后自检

1. 浏览器打开首页 → 填自己的 SendKey → 点「订阅」
   → 期望提示「确认消息已推送，请点消息里的链接完成订阅」，且手机收到一条确认推送；
   （网页会用 RSA 加密后再提交，所以**直接用 curl 发明文会被拒绝**——脚本化调用要先自己加密）;
2. 点推送里的链接 → 页面显示「订阅成功」；
3. `SELECT status, key_mask FROM m_subscriber;` → `status='1'`，`key_mask` 是掩码（不是明文）；
4. 想确认维护者自己那条也通：把某张专辑标记发布，等一个汇总周期（默认 10 分钟）看手机是否收到「新增 N 张专辑」；
5. 退订：点推送里的退订链接 → 库里 `status` 变回 `'0'`。

> 第 1 步失败先看 `PUSH_ENABLED`、`SUBSCRIBER_KEY_SECRET` 与 `SUBSCRIBER_RSA_KEY_FILE`；
> 提示「未启用加密」＝ web 没读到私钥；返回 503 是「推送未启用」；
> 返回 502 是「确认消息没推出去」（多半是 SendKey 填错或没开通服务器酱）。

## 安全边界

- **订阅者的 key 只落密文**，日志与页面一律掩码；推送失败时日志里的异常信息也会做掩码
  （SC3 的 URL 里含 key）；
- **推送正文由本站生成**，访客不能自定义内容；
- **推送地址只由 key 推导**（`*.ft07.com`），不使用访客提供的任意地址——本站不会变成往任意
  地址发消息的中继；
- 通知失败**不影响发布本身**：推送异常只记日志。

## 边界

- 发布事件缓冲在**进程内存**里，tool 服务重启会丢掉尚未汇总的那一批（重新发布时会补记）；
- 推送是**逐个订阅者串行**发的（每人一次 HTTP 调用），订阅者很多时一次汇总会花较长时间；
  订阅量上去后可以考虑改成限并发推送；
- 服务器酱 Max **不提供 Bot API**，本功能只用「推送」，不涉及 Bot 交互。
