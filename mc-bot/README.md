# mc-bot（M6 全能形态：C 模式原型 + Body Contract）

这是 **M6.0 / M6.2a** 的最小实现：不依赖服务端 mod，用 Mineflayer（vanilla 协议客户端）
在无 mod 服里"自己动、自己说"；决策与身体通过 Body Contract 解耦。

- 目标见 `docs/ROADMAP.md` 的 **M6**，设计见 `docs/DSH/全能形态_261202.md`。
- 当前只做原型：连接/spawn/聊天回话/跟随/挖/放/重连；完整 Java 决策脑尚未迁过来。

## 目录

```
contract/body-contract.mjs   观察/动作/回执/能力协商（v1，兼容 v0）
bodies/mineflayer.mjs        Mineflayer 身体适配器（observe + act：move/eat/flee/hunt/gather/sleep…）
brain/feature.mjs            观察 → 与 Java Feature 对齐的特征
brain/reflex.mjs             L0 反射（7 条，与 Java Reflex 对应）
brain/goals.mjs              L1 效用目标（survive/gather_wood/get_food/shelter/follow/return_home/idle）
brain/decide.mjs             反射 → 跟随维护 → 风险门 → 目标承诺
brain/executor.mjs           SakuraBrain：观察→决策→执行（main.mjs 默认用它）
sakura.mjs                   最小 demo（回话/跟随/闲逛），测试仍用它做对照
main.mjs                     CLI：Mineflayer 身体 + SakuraBrain + 断线重连
test/contract.test.mjs       Body Contract 纯测试（无需服务器）
test/brain.test.mjs          决策核纯测试（反射/目标/风险门/日程/承诺）
test/parity.test.mjs         trace fixture 的公式 parity（与 Java scores 只差日程倍率）
test/local-connect.test.mjs  本地 vanilla 服验收（登录/聊天/跟随/挖/放/重连）
test/survival.test.mjs       僵尸威胁下 Brain 接管 20s 不死
```

## 安装

```bash
cd mc-bot
npm install
```

## 本地验收

前置：`.data/vanilla-server` 已启动（`127.0.0.1:25665`，`online-mode=false`，`ops.json` 含 `Sakura`/`Tester`）。

```bash
cd mc-bot
npm test                       # contract + brain + parity
node test/local-connect.test.mjs
node test/survival.test.mjs    # 本地 vanilla 服需在跑
```

`local-connect.test.mjs` 会起两个客户端（Sakura + Tester），Tester 用 OP 给物品/传送，
验证：

1. 两个客户端登录并 spawn；
2. OP 命令给物品生效；
3. Sakura 被点名后回话；
4. 跟随玩家（水平距离收敛 ≤6）；
5. 挖方块（方块变化）；
6. 放方块（变成 stone）；
7. 断线重连（重新 spawn）。

## 运行

```bash
node main.mjs --host 127.0.0.1 --port 25665 --username Sakura
```

公共服（C 模式）注意：`online-mode=true` 要 `auth:'microsoft'`（当前 CLI 默认 offline）；
`version` 按服务器版本改；先征得服务器管理员同意，不要刷屏/破坏/绕反作弊。

## 已知边界（原型）

- 没有完整 Sakura 决策（Reflex/Goals/Decide 仍在 `mc-mod` Java 端）；
- 没有寻路到"任务化"（navigate/follow/explore 的持续任务语义）；
- 没有人类化移动/聊天冷却（上公共服前要补）；
- 没有 Microsoft 认证入口（CLI 目前只走 offline）。
