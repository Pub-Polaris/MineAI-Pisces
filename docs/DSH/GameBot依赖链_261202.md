# GameBot / Minaret 依赖链工程分析（2026-12-02）

> 目标：不急着接入，先把 **GameBot（dsh-work-components）→ Minaret 桥 → 服务端 NPC** 这条链的每个节点拆开，
> 判断它对 MC_DSH（Sakura）**正向能提供什么、反向会要求/限制什么**。
>
> 证据来源：
> - 已安装插件：`C:\Users\rksk1\.dsh\profiles\desktop\node_modules\dsh-work-components`（**0.4.3**）
> - 源码 HEAD：`.data/dsh-work-components-src`（**0.5.0**，含 `minecraft-neoforge-bridge/`）
> - 运行数据：`C:\Users\rksk1\.dsh\data\dsh-work-components\gamebot\`（venv 已装，游戏卡默认关闭）
> - 协议：`.data/dsh-work-components-src/src/components/gamebot/docs/minaret-v1.md` + `protocol/minaret/*`

---

## 0. 结论先行

1. **它不是"Vany/minaret"**。Vany 的 minaret 是服务端 WS 聊天/命令桥（`message`/`command`/事件）；GameBot 要的是仓库自带的
   `minecraft-neoforge-bridge`（modid `minaret`，**服务端 NPC 模式**，WebSocket 协议 v2）。两者同名不同物。
2. **当前装的是旧版 0.4.3**：没有 members/NPC 架构、没有 `mc_*` MCP 工具、**包内也没有 bridge 源码**；
   仓库 HEAD 0.5.0 才有"服务端 NPC + 每席位 AI"。要用必须 **升级插件**（npm 只到 0.4.3，需从 GitHub 0.5.0 装）。
3. **最大的可利用点**：bridge 默认在**服务端**生成 NPC（`AgentEntity extends PathfinderMob`），**不需要客户端**。
   如果只要"第二具身体"给 Sakura 做社交/协助测试，这是比开客户端更轻的路径；但**我们的 bot 目前不会把它当玩家**
   （`nearestPlayer` 只认 `ServerPlayer`），而且 ATTACK 的 `Mob` 回退可能打它——需要改我们的代码。
4. **最大成本**：bridge 必须本地 Gradle 构建（本机无 Gradle wrapper dists / 无 NeoForge 缓存，要联网下 Gradle + NeoForge 21.1.228）；
   插件升级、房间/席位绑定、member token、可能的 LLM 调用也是额外依赖。

---

## 1. 依赖图（正向：DSH → 世界；反向：我们的环境 → 各节点）

```
[DSH host/profile]
   │ 插件加载、MCP 客户端、chatroom/LLM/session
   ▼
[N2 dsh-work-components 插件]  ── settings.json / game-configs.json / .venv / member-token
   │  游戏卡启用 → 挂 MCP 工具 + 起 Python body
   ├──────────────► [N17 mc_* MCP 工具]（0.5.0 才有）
   │
   ▼
[N5 process.mjs] ──► [N6 Python FastAPI body :8766] ── REST /v1/... ──► [N9 Minaret backend]
   │                        │                                        │
   │                        ├─ [N7 member token 鉴权]               ▼
   │                        └─ [N8 session/registry/drivers]   [N9 协议 v2 WS]
   │                                                                 │ 127.0.0.1:8765
   ▼                                                                 ▼
[N16 mc-host / mc-control]  ◄── 观察/动作 ── [N10 bridge 传输层 AgentBridgeServer]
   │  每席位 LLM 循环                                           │
   ▼                                                             ▼
[N4 chatroom 房间/席位/模型]                              [N11 AgentEntity / AgentRegistry]
   │                                                             │
   └──► [N3 配置/密钥/数据]                                [N12 动作语义] [N13 语义感知]
                                                                 │
                                                                 ▼
                                                        [N20 MCS 服务端 / 世界存档]
```

反向关键约束：
- N20 要求 NeoForge 1.21.1 + 服务端重启 + `mods` 目录；NPC 数据进世界存档（`minaret_agents`）。
- N2 升级会动 DSH profile/bundle/数据迁移；N4 需要 DSH chatroom 房间与席位。
- N21 安全面（member token、WS auth、claims、allowCommands、明文 LLM key）由我们决定。
- **我们的 bot** 是 N20 里的另一个 mod（dshmc）；两者共享 tick/世界/聊天，存在行为冲突点（见 §4）。

---

## 2. 正向依赖链逐节点：它对我们能干嘛 / 它要我们给什么

### N1 DSH host / profile
- **正向**：提供 MCP 工具挂载面（就是本会话里的 `mcp__gamebot-minecraft__*`）、chatroom 房间/席位、session、模型供应商。
  没有 DSH，JS 侧的 `mc-host`/`members`/MCP 层都不存在。
- **反向**：插件必须在 profile 里启用；升级 0.5.0 要改 profile bundle 并重启应用；MCP 工具列表变化会影响我们的上下文/调用方式。

### N2 `dsh-work-components` 插件（当前 0.4.3 / 源码 0.5.0）
- **正向**：
  - 0.4.3：设置页、游戏卡开关、Python body 生命周期、旧版 `gamebot_*` MCP 工具。
  - 0.5.0：隐藏游戏卡、**member 架构**、`mc_*` MCP 工具、**bridge 源码 + 一键构建安装**（设置页 action）。
- **反向**：
  - 当前 npm 安装是 0.4.3；仓库 HEAD 0.5.0。升级不是 `npm update` 就能拿到（npm 未发布 0.5.0），要装 GitHub 版本/改 bundle；
  - 旧数据（`game-configs.json`、旧 gamebot 数据）需要迁移；每次应用启动游戏卡默认关闭。

### N3 设置/数据/venv（`data/dsh-work-components/gamebot`）
- **正向**：已建好 Python 3.12 venv（`.dsh-gamebot-ready.json`），REST 依赖已装；配置里有 bridge 所需 mods 目录、WS 地址、LLM 参数。
- **反向**：`game-configs.json` 内含 **LLM API key 明文**；member token 在数据目录；我们若要接，必须接受这个安全面或改存放方式。

### N4 chatroom 房间 / 席位 / 模型
- **正向**：把"成员"映射成 NPC（`MC_CHATROOM` → 房间席位 → member id）；每个席位有自己的模型、公开轮聊、私聊、记忆；
  这是"多个有名字的 AI 同伴"的来源。
- **反向**：Minecraft 卡必须绑定一个房间；NPC 只在**已启用且编码合法的席位**里出现；每个席位需要模型（token 成本）；
  我们的 DSH 里目前没有为 Minecraft 绑定的房间/席位（`game-configs.json` 里 `MC_AGENTS`/`MC_CHATROOM` 未配）。

### N5 `process.mjs`（Python body 生命周期）
- **正向**：起/停共享 Python REST body（默认 8766），引用计数、只杀自己拉起的子进程、退出钩子。
- **反向**：body 是单例共享的；外部已启动的 body 会返回 503（需要工作台重启）；端口/进程生命周期归 DSH 管。

### N6 Python FastAPI body（REST）
- **正向**：统一 REST 面：`/v1/games`、`/v1/sessions`、**`/v1/minecraft/members/{id}/*`**（connect/observe/actions/status/autonomy/reconcile）、
  legacy `/v1/sessions`；把"动作/观察"抽象成 JSON，方便任何语言调用。
- **反向**：需要 venv + PyPI 依赖（已就绪）；需要 member token；旧版 0.4.3 没有 members 路由（我们实测 installed `api/` 无 `members.py`）。

### N7 member token / 鉴权
- **正向**：member REST 用 `X-Gamebot-Member-Token`，把"谁能控制哪个 NPC"限制在插件内部；比裸 WS 更安全。
- **反向**：token 由插件生成在数据目录，JS 进程通过 `GAMEBOT_MEMBER_TOKEN_FILE` 下发；我们的脚本若要直接调 REST，要能拿到 token 文件。

### N8 session / registry / drivers
- **正向**：一个 member 对应一个 session/driver；支持 minaret（本路径）/ mineflayer（外部 bridge，不随包）/ civ/vision；
  会话状态、重连、快照、动作结果都从这里走。
- **反向**：driver 选择是硬依赖：Minecraft 只能用 minaret（除非提供外部 mineflayer bridge）；session 数据落到插件数据目录。

### N9 Minaret 协议 v2（WS JSON）
- **正向**：**这是唯一真正稳定的"身体 API"**。hello(agent_id) → snapshot/action_request/action_result；
  动作覆盖 look/move/attack/break/place/use/drop/select/find/容器/聊天；任务覆盖 navigate/follow/explore/stop/inspect；
  有 capability 广告、错误码、request_id、claim、代际/限流。我们就算不接 GameBot，也能按这份协议自己写客户端。
- **反向**：必须与 bridge 版本同步（bridge 1.5.1 ↔ v2）；旧版 0.4.3 的 Python 走 v1 legacy，不能控制 v2 NPC；
  `action_request` 需绑定 agent，v2 hello 必须带 agent_id。

### N10 bridge 传输层（`AgentBridgeServer`）
- **正向**：服务端 loopback WebSocket（127.0.0.1:8765），每连接先未绑定，hello 后绑定一个 agent；
  每 agent 一条通道、代际重连、限流、队列；`allowCommands` 默认 false；可 Basic Auth。
- **反向**：只绑 127.0.0.1；需要 server 侧已进世界（integrated/dedicated 均可）；端口占用与 legacy client bridge 互斥；
  服务器重启/换世界会断连。

### N11 `AgentEntity` / `AgentRegistry`（NPC 本体）
- **正向**：`minaret:agent` 实体，`PathfinderMob`，0.6×1.8，CREATURE，persistent，**36 格 SimpleContainer**；
  `AgentRegistry` 是主世界 SavedData（`minaret_agents`），有 world UUID、成员 id→实体 UUID、旧档案 adopt；
  NPC 有名字、血量、背包；可被右键打开背包（GUI 由 bridge 提供）。
- **反向**：要进世界才生成；`/minaret agent spawn <seat>` 手动生成；需要 op/cheat；世界存档会多出 SavedData 与实体；
  与我们的 FakePlayer 同服运行需要 tick/实体/权限协调。

### N12 动作语义 / claim / 验证
- **正向**：动作不是"发包"而是"世界语义"：放置读回、挖掘 expected_block、容器 find_item、放置 claim 目标格、动作 effect=confirmed/observed/unverified；
  这些对我们很有参考价值（我们也可以把自己的动作验证做得更细）。
- **反向**：需要外部 claim 签发（`minecraft-work/store+sign`）、request 幂等、限流；我们如果自写客户端要自己处理 result/claim，
  否则只能当"动作发起者"不能做施工类校验。

### N13 语义感知
- **正向**：`standable_goals`、最多 24 个 `points_of_interest`、只报可见表面、按 danger/functional/ore/unknown 分类、
  inspect_blocks 按需查询、block state；比我们现有的 Feature 更"给人看"。
- **反向**：需要 bridge 内 ray/碰撞/可见性计算（已在 mod 内）；观察数据按 world/dimension/agent 隔离；内存/带宽有预算。

### N14 持续任务（navigation / follow / explore）
- **正向**：`navigate_to`、`follow_entity`、`explore_area`、`stop_task`：服务端按 tick 执行 16 格路段，模型不用每步决策，
  超时/断线/接管/换世界上限 180s；对我们"造一个会走路的第二玩家"直接可用。
- **反向**：任务归属单个 agent；新任务停旧任务；未加载区块明确失败；需要观察快照推进判断完成。

### N15 聊天 / 私聊
- **正向**：NPC 的 `say` 生成聊天行（`<name> ...` 或 `*emote*`），可 public/private；private 目标必须是玩家名；
  服务端有 `PlayerPrivateChat`、`ChatSpeech`。可做"第二玩家说话"的测试素材。
- **反向（已按源码核实）**：`ServerLifecycle.handleChat` 公聊走 `getPlayerList().broadcastSystemMessage(...)`，
  私聊走 `target.sendSystemMessage(...)`——都是**系统消息**，不触发 `ServerChatEvent`；
  而 Sakura 的 `ServerInteract` 发话也是 `broadcastSystemMessage("<name> text")`。结果是**互相听不见**：
  NPC 的 `ServerChatEvent` 只收真实玩家聊天，Sakura 的 `ServerChatEvent` 也只收真实玩家聊天。
  要互通必须加"解析系统聊天行"或直接走 bridge/HTTP API。

### N16 `mc-host` / `mc-control`（每席位自主循环）
- **正向**：观察 → 模型决策（每席位模型）→ 工具执行 → 验证 → 再观察；任务进行时 60s 决策间隔，空闲 15s；
  公开消息/私聊/点名唤醒；有 takeover/resume；有世界记忆、房间摘要、claim 签名。
- **反向**：依赖 DSH chatroom/seat/model（token 成本）；默认会自主行动（双脑警告）；我们要用"手动身体"时需 `mc_takeover` 停掉控制循环。

### N17 `mc_*` MCP 工具（0.5.0 新增）
- **正向**：`mc_connect`、`mc_observe`、`mc_act`（动作白名单）、`mc_cancel`、`mc_status`、`mc_disconnect`、`mc_takeover`、`mc_resume`。
  这是**最省事的接入面**：我们在本会话里就能控制自己的 NPC，不用自己写 WS 客户端。
- **反向**：只有 0.5.0 有；调用者必须是"席位"（不能随便传 member_id）；`mc_act` 在自主控制会话持有时会拒绝，要先 takeover；
  legacy `gamebot_*` MCP **不能控制 v2 NPC**（README 明确）。

### N18 可选 legacy 客户端桥
- **正向**：`legacyClientBridge=true` 时控制 `Minecraft.player`（真客户端角色），可加入**未装 mod 的服务器**；
  对"真实人类输入/视角/截图"有价值。
- **反向**：需要客户端开着、客户端 NeoForge 1.21.1 + 同名 mod、配置 `legacyClientBridge`；与 NPC 模式互斥；
  v0.5.0 主推 NPC 模式，legacy 是兼容路径。

### N19 构建工具链（bridge jar）
- **正向**：`minecraft-neoforge-bridge` 是完整 Gradle 工程（Java 21、ModDev、NeoForge 21.1.228、Java-WebSocket jarJar），
  产出 `minaret-1.5.1.jar`（README 里 1.1.0 是旧文本）；0.5.0 设置页有"打包下载并安装"按钮。
- **反向**：**本机没有 Gradle wrapper dists、没有 NeoForge/Gradle 缓存** → 首次构建要联网下 Gradle + NeoForge（国内可能走镜像/很慢）；
  当前 0.4.3 没有这个构建按钮，要手工 `gradlew.bat build` 或升级 0.5.0。

### N20 Minecraft 服务端 / 世界
- **正向**：MCS 是 NeoForge 1.21.1（21.1.267），满足 bridge 的 `[21.1,)` 与 MC `[1.21.1,1.21.2)`；装上 mod 就能在**服务端**生成 NPC。
- **反向**：要停服→放 jar→重启；NPC/世界数据进 `minaret_agents`；我们的 `deploy-mod` 只断言 dshmc jar 唯一（加 minaret 不冲突），
  但 e2e 测试服会多一个 mod；世界快照/回滚要包含 NPC 存档；NPC 的 tick/寻路/动作会占我们的 tick 预算。

### N21 安全面
- **正向**：默认 loopback + 可选 auth + `allowCommands=false` + member token + claim；比开放 RCON 更收敛。
- **反向**：一旦开 `allowCommands` 或暴露端口，等于给外部 OP；LLM key 明文在插件数据；`mc_act` 可放置/破坏/丢物品；
  NPC 的 36 格背包/仓库可被玩家 GUI 打开——需要明确"测试世界专用"。

---

## 3. 反向依赖链：从我们的环境反推

| 我们这边 | 被谁依赖 | 影响 |
|---|---|---|
| MCS NeoForge 1.21.1 / 21.1.267 | bridge 的版本范围 | 兼容；但 mod jar 必须放服务端 `mods` 并重启 |
| 测试服 `.data/testserver` | e2e / bridge 测试 | 可先装这里验证，避免污染 MCS；世界快照要连带 NPC 存档 |
| 我们的 dshmc mod（Sakura） | 同服运行 | NPC 是 `PathfinderMob`：不是玩家；ATTACK 的 Mob 回退可能打它；Say 不解析系统聊天；social 不认它 |
| `deploy-mod.mjs` | mods 目录 | 只断言 dshmc jar 唯一，加 minaret 不会报错；但 e2e 前后要清理 NPC |
| DSH profile | 插件升级 0.5.0 | 需要改 bundle/重启；旧 npm 0.4.3 无 members/bridge 构建按钮 |
| chatroom/席位 | NPC/自主循环 | 需要绑定房间 + 已启用席位 + 模型；否则没有 member id，也就没有 NPC |
| 数据目录 | member token / LLM key / 日志 | 安全敏感；不要把 `game-configs.json` 带进仓库 |
| 网络 | 首次 Gradle/NeoForge 下载 | 无缓存，构建是最大一次性成本 |
| 客户端（可选） | legacy 客户端桥 | 要客户端开着；我们没有"真第二玩家"账号需求时可不走 |

### 我们 bot 与 NPC 的具体冲突点（代码级）

| 位置 | 现在行为 | 遇到 NPC 会怎样 | 需要改什么 |
|---|---|---|---|
| `ServerInteract.nearestPlayer` | 只返回 `ServerPlayer` | 看不到 NPC（不会跟随/协助/陪坐） | 增加 `nearestCompanion`（按 entity type `minaret:agent`） |
| `BrainRunner` ATTACK | 先 Monster，再 `Mob.class` 回退 | 附近没怪时可能把 NPC 当 `Mob` 攻击 | 过滤 `AgentEntity`/entity type |
| `ServerEvents.onChat` | 只处理 `ServerChatEvent` | NPC 的 `<name> ...` 是系统消息，Sakura 不会回；Sakura 发话也是系统消息，NPC 也听不见 → **双向聋** | 监听系统消息/双方改成 player.chat，或走 bridge/HTTP 直连 |
| `HUNT` | 只找 `Animal` | NPC 是 CREATURE，不是 Animal → 不会误杀 | 无需改 |
| `FLEE` | 只找 `Monster` | NPC 不是 Monster → 不逃 | 无需改 |
| `social` 记忆 | `notePlayerSeen(name,...)` | NPC 名字不在 player seen 里 | 用 `noteCompanionSeen` 或复用 social 记录 |
| `Say` 发送 | `broadcastSystemMessage("<name> text")` | NPC 的 ServerChatEvent 收不到 | 双方约定一套 chat 协议（系统行解析或 API） |
| `stats`/`player` 命令 | 只报真实玩家 | 看不到 NPC | 增加 companion 段 |
| e2e / selftest | 只依赖 dshmc jar | 多 mod 不报错；但 NPC 若生成会改世界 | 测试世界专用，结束 remove NPC |

---

## 4. 可选接入路径与依赖子集

| 路径 | 需要的节点 | 不需要 | 我们能得到 | 成本/风险 |
|---|---|---|---|---|
| **O0 现状** | 无 | 全部 | 没有第二身体 | 0 |
| **O1 bridge 最小** | N9/N10/N11 + N19 构建 + N20 服务端 | DSH 插件/房间/LLM、客户端 | 服务端 NPC，可 WS 脚本控制 look/move/attack/place/break/chat | 要自写协议 v2 客户端；Gradle/NeoForge 下载；NPC 代码适配 |
| **O2 插件完整** | N1–N17 全链 | 客户端 | `mc_*` MCP 直接控制 NPC；可选每席位 LLM 自主 | 升级 0.5.0、房间/席位/模型、token、双脑/成本；仍要构建 bridge |
| **O3 legacy 客户端** | N18 + N19 + 客户端 | 服务端 mod（若连他人服） | 真客户端玩家（`Minecraft.player`），可用于真实输入/视角 | 客户端常开；mod 装客户端；配置 legacy；与 NPC 模式互斥 |
| **O4 我们自己的第二 FakePlayer** | 我们 mod | 上述全部 | 服务端可控第二角色，能直接复用我们的 Feature/社交代码 | 要自己写行为脚本/AI；但零外部依赖、零插件升级 |

**如果目标只是"给 Sakura 一个可控制的第二身体做社交/协助测试"**：
- 最省外部依赖：**O4**（在自己 mod 里做第二 FakePlayer/脚本角色）；
- 想要真实世界动作多样性且能接受构建：**O1**（NPC + 自己的 WS 客户端）；
- 想少写协议代码但接受插件升级/LLM：**O2**；
- 想要真客户端画面/输入：**O3**。

---

## 5. 工程量与验收（如果走 O1/O2）

- **升级插件 0.5.0**：从 GitHub release/源码安装到 profile；`pnpm`/bundle 调整；重启；数据迁移检查（game-configs/member-token）。风险：插件是 DSH 系统插件，升级失败会影响整个 profile。
- **构建 bridge**：JDK 21 已有；Gradle wrapper 无 dists → `gradlew.bat build` 会下载 Gradle 8.x；ModDev 会拉 NeoForge 21.1.228（maven.neoforged 在国内慢/需镜像）；产物 `build/libs/minaret-1.5.1.jar`；装到 testserver `mods`（先测试服）。
- **服务端配置**：`config/minaret-common.toml`：enabled=true、port=8765、auth 可空、allowCommands=false、maxAgents=1、scanRadius=8、legacyClientBridge=false。
- **NPC 验证**：`/minaret agent spawn seat-test` → `mc_connect`/WS hello(agent_id) → observe → say/move_to → 位置/聊天变化。
- **与 Sakura 的隔离测试**：先在 `.data/testserver` 只跑 minaret+Sakura，检查：
  - NPC 是否被 Sakura 攻击（ATTACK fallback）；
  - NPC 聊天是否触发 Say；
  - tick/实体/世界快照是否变化；
  - e2e 是否仍全绿（NPC 未生成时不应受影响）。
- **MCS 上线**：备份世界（已有 `world-backups`）；停服装 jar；重启；先 spawn 一个测试 NPC；观察 10–30 分钟；再决定是否长期保留。

---

## 6. 未决问题（需要实测/用户定）

1. 0.5.0 插件是否必须从 GitHub 装（npm 未发布）？是否愿意承担 profile 升级风险？
2. 是否接受"先只做 O4（自己写第二 FakePlayer）"而不引入外部队列？
3. bridge 构建能否走通（网络/Gradle/NeoForge）？需要先做一次构建实验（不改任何在跑的服）。
4. NPC 与 Sakura 的社交测试：允许修改我们的 bot（nearestCompanion/ATTACK 过滤/系统聊天解析）吗？
5. 安全：LLM key 明文、member token、NPC 背包/放置权限，是否只在测试世界开启？
