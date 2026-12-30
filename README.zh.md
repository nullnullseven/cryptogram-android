<p align="center"><img src="docs/icon.svg" width="128" alt="Cryptogram"></p>

# Cryptogram Android 版

*电报，邮差也能读；密报，只有收件人能读。*

[English](README.md) · [Русский](README.ru.md) · [العربية](README.ar.md)

> 开发者的母语不是中文。如有语言错误，敬请谅解，也欢迎指正。

Cryptogram 是 Telegram Android 版的非官方分支。它为普通私聊和群组加入了基于 Signal 开源库的端到端加密：点一下锁形图标，Telegram 服务器看到的就只有密文，而不是您的消息。

许多人以为 Telegram 聊天默认是加密的，其实并非如此。云端聊天（普通私聊、公开和私密群组、频道以及与机器人的对话）没有端到端加密：消息从客户端传到服务器的途中是加密的，但到了服务器上会被解密，Telegram 可以访问其内容。因此，从技术上讲，Telegram 团队能够看到所有消息、点赞以及您在应用中的操作。其大致原理可参阅文章[《Telegram 服务器能保存什么》](https://github.com/nullnullseven/telegram-mtproto-server-analysis/blob/main/mtproto-telegram.md)（英文）。

多年来，安全专家和人权捍卫者一直批评官方 Telegram 对用户隐私和通信保密的保护不足。Cryptogram 在开发时参考了他们的建议。

**安全专家和人权捍卫者谈 Telegram：**

* [密码学家 Matthew Green：Telegram 真的是加密通讯应用吗？](https://blog.cryptographyengineering.com/2024/08/25/telegram-is-not-really-an-encrypted-messaging-app/) (英文)
* [密码学家 Matthew Green：Telegram 针对 Signal 的宣传攻势](https://x.com/matthew_d_green/status/1789687898863792453) (英文)
* [IEEE Spectrum：Telegram 可能并不像它宣称的那样安全](https://spectrum.ieee.org/telegram-security) (英文)
* [rys.io：通过网络流量追踪 Telegram 用户](https://rys.io/en/179.html) (英文)
* [Symbolic Software：MTProto 评析](https://symbolic.software/blog/2026-05-21-telegram-mtproto-review/) (英文)
* [Whonix：Telegram 的不足](https://www.whonix.org/wiki/Telegram) (英文)
* [2021 年发现的 MTProto 弱点](https://mtpsym.github.io/) (英文)
* [Access Now：呼吁 Telegram 保护用户权利](https://www.accessnow.org/press-release/telegram-protect-the-rights-of-500-million-people/) (英文)
* [新闻自由基金会：Telegram 收到的数据索取请求越来越多](https://freedom.press/digisec/blog/telegrams-growing-mountain-of-data-requests/) (英文)
* [TechCrunch：专家谈 Telegram 仅有 30 名工程师的团队](https://techcrunch.com/2024/06/24/experts-say-telegrams-30-engineers-team-is-a-security-red-flag/) (英文)
* [Just Security：Telegram 的安全假象](https://www.justsecurity.org/99869/telegrams-security-sham/) (英文)
* [Mashable：Telegram 默认不提供端到端加密](https://mashable.com/article/russia-telegram-encryption) (英文)
* [First Department：如何选择安全的通讯应用](https://dept.one/memo/safe-messenger/) (俄文)
* [404 Media：Telegram 如何向美国政府提供数据](https://www.404media.co/heres-what-telegram-giving-data-to-the-u-s-government-looks-like/) (英文)
* [Encrypt It Already：Telegram 应默认加密私聊](https://encryptitalready.org/) (英文)

## 锁的工作原理

**在这里，Telegram 只是邮差。** 消息在发送之前就已在您的手机上加密，并且只会在聊天对方的手机上解密。Signal 私钥在手机上生成，绝不会发送给 Telegram：经过其服务器的只有加密数据和公钥，仅凭这些无法读取聊天内容。要确认公钥在传输途中没有被人替换，请与对方核对数字。

* **是否加密由您决定。** 锁默认是打开的，这样您可以像往常一样与不使用 Cryptogram 的人聊天：他们无法阅读加密消息。不上锁时，聊天仍是普通的 Telegram 聊天，顶部会有相应提示。
* **加密内容：** 文字、照片、视频、语音消息、文件和贴纸。
* **只有聊天成员拥有密钥。** 密钥在成员的手机上生成并保存。
* **密钥受双重保护：** 传统加密（X25519）和抗量子加密（ML-KEM-768）。要破解传输中的密钥，必须同时攻破这两层。
* **核对数字。** 当面或通过电话与对方核对屏幕上的数字，即可确认没有第三方介入。
* **提醒：** 出现新密钥、新手机或新成员时会发出提醒。
* **点赞默认关闭，** 因为点赞不会加密。您可以在设置中开启，但这样 Telegram 就会看到每一个点赞。
* **每个账号最多三部手机，** 每个加密群组最多 50 人。
* **聊天和密钥的备份** 只保存在您的手机上，并受密码保护。

聊天各方都必须安装 Cryptogram。在普通 Telegram 中，看到的将是一串字母，而不是消息内容。

## 锁不能隐藏什么

* 您与谁联系、何时联系以及联系的频率；
* 消息和文件的大小；
* 群组名称和群组成员；
* 您的电话号码、IP 地址和 Android 版本。

通话和 Telegram 自带的私密聊天与官方应用中完全一样。

## 为什么不使用自带的私密聊天

* Telegram 使用自创的 MTProto 协议，该协议曾被发现存在漏洞，使服务器能够在用户毫无察觉的情况下解密私密聊天；该漏洞早已修复（参见 [The Most Backdoor-Looking Bug I’ve Ever Seen](https://words.filippo.io/telegram-ecdh/)，英文）；
* 据我们所知，Telegram 没有经过全面的独立安全审计：其服务器代码不公开。研究人员分析过协议本身，并发现了其中的弱点；
* 私密聊天没有备份：换新手机后，旧的私密聊天就会丢失；
* 私密聊天不支持群组（只能一对一）。

我们有意没有对私密聊天做任何改动，把这项工作留给 Telegram 的开发者。

## 坦诚谈安全

* 加密基于开源的 [libsignal](https://github.com/signalapp/libsignal) 库，但将它融入 Telegram 聊天的方式是我们自己设计的。我们已尽力仔细检查代码的安全性，但**这并不是完整的 Signal 协议，也没有经过独立审计。**
* 没有绝对的安全。如果手机感染了恶意软件，或在未锁定时落入他人之手，加密也无济于事。
* 如果通信关系到某个人的生命或自由，请使用 [SimpleX](https://simplex.chat) 或 [Signal](https://signal.org)：这些应用经过了多次独立审计。

## 为什么它在手机上看起来像 Telegram

这是有意为之：别人看到您的手机时，没有必要知道您在使用加密。如果图标和名称不同，Cryptogram 用户就会在人群中显得突出；这种伪装有助于避免不必要的盘问和额外的检查。因此我们在这里明确说明：这是一个分支版本，不是官方应用。

## 其他新增功能

* 秘密密码：用它打开应用时，不会显示加密聊天、Cryptogram 设置以及您指定的账号；
* 新闻流：汇集频道、网站 (RSS)、Mastodon、Bluesky、Nostr、YouTube 和 GitHub 的内容，支持屏蔽词和话题标签。Telegram 以外的图片只有点按后才会加载，并由一个无法访问网络和您的密钥的独立进程打开。新闻流特意做得极简：代码越少，出现错误和漏洞的可能性就越小；
* 新版本提醒：应用每天向 GitHub 查询一次最新版本号。可以关闭；F-Droid 版本没有此功能；
* 无需订阅即可收藏公开频道（可在新闻流中阅读）；
* 打开链接前先询问，并清除链接中的跟踪参数；
* 每次应用锁定时，内置浏览器都会清除历史记录、Cookie、缓存和网站数据（需设置锁定码）；
* 隐藏真实的手机型号；
* 默认 5 分钟后自动锁定、通知不显示内容、隐藏电话号码；
* 默认匿名发送星星和礼物；
* 关于绕过网络封锁的建议；
* 极简外观（没有底部栏）和赛博朋克主题。

## 使用指南

以下是示意图，不是屏幕截图：您手机上的颜色和细节可能略有不同。

### 聊天中的锁

| 锁已打开 | 锁已锁上 |
|---|---|
| <img src="docs/guide/zh-chat-open.png" width="300" alt="锁已打开的聊天"> | <img src="docs/guide/zh-chat-locked.png" width="300" alt="锁已锁上的聊天"> |
| **1.** 点按锁图标，然后点按“开启”。对方也需要在自己的手机上这样做。<br>**2.** 进一步了解 Telegram 能看到什么。 | **1.** 绿色的锁：消息已加密。点按它可以与对方核对数字（“核对密钥”），也可以把锁打开。<br>**2.** 和 **3.** 备份也在这里。 |

* **橙色的锁** 表示这部手机尚未接入此聊天的加密。点按锁图标即可接入。
* **收藏夹中的锁** 会把收藏夹变成保险箱：新的记录和文件都会加密。

### 菜单与设置

| 聊天列表上方的三点菜单 | 设置 → 隐私与安全 |
|---|---|
| <img src="docs/guide/zh-menu.png" width="300" alt="聊天列表上方的菜单"> | <img src="docs/guide/zh-settings.png" width="300" alt="“隐私和安全”页面"> |
| **1.** 赛博朋克风格主题。<br>**2.** 没有底部栏的简洁界面。<br>**3.** 新闻动态：频道、网站和 Nostr。<br>**4.** 频道书签。 | **1.** 锁定码，其中还有备用密码和隐藏聊天列表。<br>**2.** 备份以及您的其他手机。<br>**3.** 说明：Telegram 能看到什么。<br>**4.** 检查账号和手机的防护情况。<br>Cryptogram 的其他开关在下方。 |

* **备份。** 点按“开启备份”并设置密码。备份保存在手机“下载”目录的“Backup”文件夹中。请同时复制一份到电脑：手机一旦丢失，没有备份就无法找回加密聊天。
* **备用密码** 打开应用时，不会显示加锁的聊天和您选择隐藏的聊天。请先设置普通的锁定码。
* **为频道添加书签。** 打开一个公开频道，点按三点菜单，再点按“加入书签”。无需订阅。
* **在动态中添加网站、Mastodon、Bluesky 和 Nostr。** 打开频道动态流，点按“网站 (RSS)”，那里列出了可以添加的内容。要从动态中移除某个频道或网站，请长按它的任意一条内容。

## 两个版本

| | 含 Google | 无 Google（F-Droid） |
|---|---|---|
| 下载 | [GitHub](https://github.com/nullnullseven/cryptogram-android/releases) | [GitHub](https://github.com/nullnullseven/cryptogram-android/releases)、[Zapstore](https://zapstore.dev/apps/org.cryptogram.messenger) |
| Google 服务 | 有 | 无 |
| 通知 | 通过 Google 或自有连接 | 自有连接 |
| 地图 | Google | OpenStreetMap（MapLibre、OpenFreeMap） |
| 表情符号 | Apple | Noto 和 Twemoji |
| 加密 | 相同 | 相同 |

## 如何验证应用由此代码构建

您需要 Linux、git 以及 podman 或 docker。

```sh
git clone --recursive -b v13.4.6-1 https://github.com/nullnullseven/cryptogram-android
cd cryptogram-android
sh reproduce/build.sh
python3 apkdiff.py TMessagesProj_App/build/outputs/apk/afat/release/app.apk downloaded.apk
```

`v13.4.6-1` 是发布版本的标签：请换成您所下载版本的标签。无 Google 版本的标签以 `-fdroid` 结尾。

`apkdiff.py` 会比较两个文件的内容。唯一的差别应当是签名。

## 支持本项目

Cryptogram 是免费的，任何功能都不依赖捐赠。如果它对您有用，欢迎支持它的开发：

**Monero (XMR)**
```
8C2yWmpDVKY29Rg54DHy6M9JxCLTxJrB3NKMcXnWeNYD58USoPBqzGp7iALfEEvkiJAsNjxrfmMZNFKcAwKtUFby8UkDQRt
```

**Zcash (ZEC), 隐私地址**
```
u1v6kc57pdtum5jjrwjq080sjvf6mvfxh42pqxz5e89zyjnqcj9pec7kprrannen0dqwnahg8jpmtm2hnq6pstwxjhfz3hllph4g6pksvx
```

**Zcash (ZEC), 透明地址**
```
t1Npz7jgAtfCQV7Y2qWpZnEqAPMyUHqeVVe
```

**Bitcoin (BTC)**
```
bc1ql2vfup3wq5u75zey354ve2f3ujssnr00jghxz9
```

**Ethereum (ETH)**
```
0xCa7Df21cFD16f1b8498De0a5434a0CeAbFAdf1Bf
```
**Tron (TRX)**
```
TNroZrpSVihoGVcyGmd2QAUwaPwTxhXcqN
```
**Gram (TON)**
```
UQCtgzCNJ-BSsRy5RoW2fVsfuWJPKHh_enmLdJzmcuo6tpQA
```

Monero 和 Zcash 隐私地址最能保护您的隐私：其他货币的转账对所有人可见。

## 许可证与致谢

Telegram 的代码采用 GPL-2.0 或更高版本许可，libsignal 采用 AGPL-3.0 许可。整个应用按 GPL-3.0 与 AGPL-3.0 的条款发布。

感谢 [Telegram Android 版](https://github.com/DrKLO/Telegram)、[Signal](https://github.com/signalapp/libsignal)、[Mercurygram](https://github.com/Mercurygram/Mercurygram)（从源代码构建库、无 Google 版本及其他修正）和 [Partisan-Telegram-Android](https://github.com/wrwrabbit/Partisan-Telegram-Android) 的作者。部分修正来自 [Inugram](https://github.com/teidesu/inugram)（MIT）。详情见 [NOTICE.md](NOTICE.md)。
