> ⚠️ **LEGACY / 已废弃（2026-11-29）** —— 本文档描述的是"客户端桥 + DSH 插件驱动本地玩家"的旧架构。
> 该架构已被**服务端假玩家 + 专用服**取代（见 `docs/ARCHITECTURE.md` 与 `docs/THESIS.md`），
> 代码仍在仓库（`mc-player/` / `brain2/`）但**勿参考、勿在其上继续开发**。
# dsh-plugin-mc-player

让 DeepSeek Harness 里真的有一个 Minecraft 玩家。

## 它解决什么问题

之前的 MC 插件把底层操作直接丢给模型：走两格、挖一块、看一眼，每件事都要一次调用。
结果就是**一个动作几十次往返**，慢、贵，而且模型容易在中间停下来请示。

这个插件换了做法：

| 旧做法 | 这个插件 |
| --- | --- |
| `mc_move` 走 2 格 | `mc_do { action: "gather_wood", count: 20 }` 一次砍完 |
| 每一步都要模型判断 | 寻路、挖、重试都在插件内部完成 |
| 卡住了反复重试 | **停滞检测**：位移动不动就立刻返回原因 |
| 靠截图猜方块 | **`mc_view` 返回真实方块名**，数字是硬数据 |

## 工具

| 工具 | 作用 |
| --- | --- |
| `mc_connect` | 连服务器（离线账户），返回真实版本、坐标、寻路状态 |
| `mc_disconnect` | 断开 |
| `mc_status` | 坐标、血量、饥饿、时间、维度、玩家、背包 |
| `mc_view` | **自上而下字符地图**（上方=北）+ 正对着的方块 |
| `mc_scan` | 按名字扫附近方块，给数量 / 最近距离 / 最近坐标 |
| `mc_move` | 走到坐标或玩家身边 |
| `mc_do` | 语义动作：`gather_wood` / `mine` / `attack` / `eat` |

`mc_view` 的地图图例：

```
@=你  .=空气  +=草  _=土  :=沙/砾  #=石  T=原木  L=树叶
~=水  ^=熔岩  *=矿石  C=容器/台  i=光源  S=雪  o=其它
```

> 为什么用字符地图而不是截图：**方块名是硬数据，截图要靠猜**。
> 之前把桦木粗的树干认成"人工石柱"、把自己的房子认成"砂岩阶地"，都是图看错。
> 字符地图便宜、精确、还能直接喂给后续判断。

## 依赖

运行时**不声明 npm 依赖**（本机 registry 不通）。插件从 profile 的这些位置解析：

```
$DSH_PROFILE_DIR/vendor/mc-deps/node_modules   ← 优先
$DSH_PROFILE_DIR/node_modules
<插件目录>/node_modules
```

需要的包：`mineflayer` `mineflayer-pathfinder` `mineflayer-collectblock`
`mineflayer-tool` `mineflayer-pvp` `vec3`。

## 安全约束

- **停滞判定**：`stagnationMs` 内位移不足 `stagnationDistance` 格 → 直接放弃并返回原因，不闷头重试。
- **危险方块回避**：`avoidBlocks` 里的方块（熔岩、火、基岩）不会被 `mc_do` 挖。
- **掉出世界检测**：Y < -64 时记 `void` 事件。
- **不声明 fly**：没有客户端位移接口，避免旧插件那种"脱节坠入虚空"。

## 配置

见 `cordis.patch.yml`。安装后在 DSH 设置里改，改完即时生效（不用重启）。

| 键 | 默认 | 说明 |
| --- | --- | --- |
| `defaultHost` / `defaultPort` | `127.0.0.1` / `25565` | 默认服务器 |
| `defaultUsername` | `DSHAgent` | 离线账户名 |
| `defaultVersion` | `1.21.1` | MC 版本 |
| `actionTimeoutMs` | `120000` | 单个动作超时 |
| `viewRadius` | `16` | 感知半径 |
| `stagnationMs` / `stagnationDistance` | `6000` / `1.5` | 卡住判定 |

## 已知限制

- 只能连**离线验证**（`online-mode=false`）的服务器；正版认证没做。
- 没有走 `mineflayer-auto-eat` 的自动进食，吃要显式调 `mc_do {action:"eat"}`。
- 合成与熔炼**还没做**（下一版）。
- `mc_view` 只给地表方块，不穿透地下。
