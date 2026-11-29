# 架构

> 目标：一个跑在**真实服务端进程**里的玩家。没有客户端窗口也能活着、能看见、能被看见。

## 分层

```
单人世界 / 专用服（服务端进程内）
├── server/FakePlayer        假玩家（继承 ServerPlayer，无客户端连接）
├── server/ServerActions     走 / 爬 / 挖 / 放 / 用 / 打（每 tick 推一步）
├── brain/BrainRunner        挂在 ServerTickEvent.Post，每 tickMs 决策一次
│   ├── brain/Snapshot       从 ServerLevel 直接读世界 → Feature
│   ├── brain/Reflex         L0 保命，有否决权
│   ├── brain/Goals          L1 效用评分（特征相乘，前置条件不独立加分）
│   ├── brain/Decide         L1 → 动作
│   └── brain/Plan           L2 合成链（供 Goals 用）
└── bridge/*                 服务端 HTTP 桥、服务端权威合成、聊天钩子、配置

客户端（只有我们自己开 bot 客户端时才装；PCL 正常启动的客户端里 mod 全程休眠）
├── config/ConfigScreen      F9 配置界面
└── bridge/CommandExecutor   旧的「驱动本地玩家」半边，默认关闭（见下）
```

## 三侧的边界

| 侧 | 谁在跑 | 能不能碰玩家输入 | 什么时候用 |
| --- | --- | --- | --- |
| **专用服** | `FakePlayer` + `BrainRunner` | 不碰任何真实玩家 | 主运行环境（headless，推荐） |
| **单人世界客户端** | 同一个 JVM 里：客户端 + 内置服务端 | 服务端 tick 卡顿 = 玩家的操作延迟 | 只想在旁边看她时的开发环境 |
| **纯玩家客户端** | 只有 `TickHook` 的极小钩子 | 不碰 | 用户正常玩 |

`Config.ACTIVE = CLIENT_BOT || autoSpawn`：两个系统属性都没有 → **整个 mod 休眠**，
只注册 `/dshmc` 指令。这是「装上但什么都不做」的保证，改这块之前先看 `docs/DSH/输入延迟_261129.md`。

## 决策分层

```
L0 反射（Reflex）    保命，最高优先，有否决权，永不学习
L1 目标（Goals）     效用 Σw·x 选目标；特征相乘 = 前置条件
L2 规划（Plan）      合成链；「下一步做什么」还没接进目标层
L3 技能（ServerActions / 原语） 走路、挖、放、用、打
```

硬要求（来自 `DIRECTION.md`）：**目标层不能只是手写规则表**，要能靠骨架组合出没预设过的动作序列；
LLM 只在 L0/L1 没把握时被叫醒，不放在关键路径上。

## 关键数据流

```
ServerTickEvent.Post
  → BrainRunner.onServerTick（每 tickMs=500ms）
      → Snapshot.read(p)            读世界（服务端主线程、只读、不序列化）
      → Decide.decide(feature)      纯函数
      → execute(action)             调 ServerActions
  → FakePlayer.tick（每 tick）
      → ServerActions.tick(p)       推进当前路径 / 精细靠近
```

HTTP 桥（仅当 `CLIENT_BOT`）：客户端每 200ms POST 状态给 DSH 插件；项目主链路**不依赖**它。

## 模块耦合约定

- `AStar` 不依赖 Minecraft（`Voxels` 接口），可以离线单测（`tools/test-astar.mjs`）。
- `ServerActions` 是唯一改服务端玩家位置/方块的地方；`BrainRunner` 只做决策与编排。
- 任何**同步**工作都在服务端 tick 线程上：单项超过 ~10ms 就必须带预算（见 A* 的 12ms 死线）。
