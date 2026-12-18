# RSLB Lite

Minecraft Paper/Folia 插件，实现 Mojang 正版登录与 Yggdrasil 外置登录（如 LittleSkin）共存。

## 功能

- **双登录源共存**：正版玩家与外置登录玩家可在同一服务器内共存
- **皮肤修复**：通过 MineSkin 将外置登录皮肤转换为正版签名纹理
- **Profile Key 校验控制**：可关闭客户端公钥校验，兼容 LittleSkin 等外置登录
- **用户名正则约束**：可配置正则表达式过滤不合规用户名
- **配置热重载**：`/rslb reload` 无需重启即可生效

## 命令

| 命令                    | 说明          | 权限                  |
|-----------------------|-------------|---------------------|
| `/rslb help`          | 显示帮助列表      | `rslb.base`         |
| `/rslb info`          | 查看自己的登录档案   | `rslb.info.oneself` |
| `/rslb info <player>` | 查看指定玩家的登录档案 | `rslb.info.other`   |
| `/rslb reload`        | 重载配置文件      | `rslb.reload`       |

## 权限节点

| 节点                  | 默认   | 说明       |
|---------------------|------|----------|
| `rslb.base`         | true | 基础命令权限   |
| `rslb.tab.complete` | true | Tab 补全权限 |
| `rslb.reload`       | op   | 重载配置     |
| `rslb.info.oneself` | op   | 查询自己     |
| `rslb.info.other`   | op   | 查询他人     |

## 配置

### config.yml

```yaml
settings:
  debug: false              # 调试日志
  welcome-message: true     # 欢迎消息
  profile-key-verify: false # 客户端公钥校验（false=不校验，兼容外置登录）
  name-allowed-regular: '^[0-9a-zA-Z_]{3,16}$'  # 用户名正则
  metrics-enabled: true     # bStats 统计
```

### services/

每个验证服务一个 YAML 文件：

- `official.yml` - Mojang 正版验证
- `littleskin.yml` - LittleSkin 外置登录

配置项包括：`id`、`name`、`serviceType`、`initUUID`、`initNameFormat`、`skinRestorer`、`yggdrasilAuth` 等。

## 构建

```bash
./gradlew build
```

输出：`build/libs/RSLB-Lite-x.x-all.jar`

## 环境要求

- Java 25+
- Paper/Folia 26.4.1（`paperDevBundle("26.4.1.build.+")`）

> **26.4 兼容说明**：26.4 的原版登录握手改为 X25519 + HKDF 双向会话密钥协商
> （`SessionKeyExchange` / `SessionKeys`），并新增 `ApplyOptions` 确认阶段；
> 本插件已按新协议重放握手（拦截 LoginStart → 下发 `ClientboundKeyPacket`
> → 校验完整性签名 → 下发 `ApplyOptions(FLAG_ENCRYPTION)` → 客户端回
> `OptionsApplied` 后安装双向加密 → hasJoined 校验 → 交还原版状态机）。
> 由于 configurate 在 26.4 中由 GeyserMC 分支提供，`configurate-yaml`
> 的包名变为 `org.geysermc.configurate.yaml`（已在打包时重定位）。
>
> **26.4.1**：原版新增 `ChannelAttributes.KEY_EXCHANGE_PROTOCOL_VERSION` 通道属性，
> 允许代理/协议转换插件覆盖参与密钥派生的协议版本，插件已同步读取该属性。
>
> **ViaVersion / ViaBackwards**：26.4.1 服务端 + ViaBackwards 5.13.2 时，低版本客户端
> 也能完成登录握手与认证。ViaBackwards 会用旧的 RSA 握手对接低版本客户端，低版本客户端
> 提交给会话服务器的是旧版 SHA-1 serverHash；插件会自动向 Via 查询该重定向并在自己的
> hasJoined 请求中使用旧 hash（未安装 Via 时无影响）。

## 许可
本项目为原创项目，采用 GPL-3.0 开源协议。  
本插件皮肤修复功能部分参照 [SkinsRestorer](https://GitHub.com/SkinsRestorer/SkinsRestorer/) 。

## 支持这个项目
如果你觉得这个项目对你有帮助的话欢迎[支持](https://www.RSerene.com/about/sponsor.html)我们！