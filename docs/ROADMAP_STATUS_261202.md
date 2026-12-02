# ROADMAP 当前状态（2026-12-02 01:10）

> 给用户的一页总览：每个里程碑现在到哪、证据在哪、还剩什么。详细路线见 `docs/ROADMAP.md`。

## 里程碑总表

| 里程碑 | 状态 | 关键证据 |
| --- | --- | --- |
| M0 地基 | ✅ | 54 个自检场景；三层测试（L0/L1/L2）；世界快照回滚 |
| M0.5 基础层 | ✅ | Schedule / Exploration / FallProbe / WallProbe；trace-train / eval-run fixture |
| M1 生存自足 | ⏳ **待 MCS 审计 #2** | 2026-12-02 再修 WANDER 无目标卡死 + 120s 内连续死亡强制换安全点；测试服 e2e 65/65；真服 4h 数据 13 次死亡（3.25/h）仍待 2h 窗口收口 |
| M2 日常与目标 | ✅（建造改手动） | 探索、整理、骑猪/骑船、24h 动机、自主决策 100%；**自动盖屋/围庇护所已按用户口径移除**，夜间跟随人+插火把 |
| M3 关系与对话 | ✅ | 接话、多轮、跨重启记忆、回复率统计、familiarity 关系量化 |
| M4 学习闭环 | ✅（仅 survive 混合） | 混合策略过门禁并上线：rule+survive 用模型，acc 97.9% / macroF1 73.4% > 规则 60.9%；线上 basis rule 96%/policy 4% |
| M6 全能形态（C/S） | ⏳ **进行中：M6.0/M6.2a/M6.4a/M6.1-MVP 已通** | M6.0 Body Contract v0 ✅；M6.2a 本地 7 项 ✅；M6.4a 决策核接 Mineflayer；M6.1 S 模式 MVP（`tools/selfhost.mjs` + selfhost test PASS）；公共服/完整记忆迁移待做 |
| M5 像人评估 | ✅ **改为客观指标（盲评 optional）** | 用 trace/audit 的死亡、卡死、动作成功率、资源增量、聊天回复率等世界真相指标；真人盲评降级为可选，理由：MC 玩家行为多样、人类评价噪声大（用户 2026-12-02） |

## 本轮之后新增（相对 roadmap 文档）

- 生存修复：溺水自救、死亡循环（重生无敌+撤离）、石剑、点灯、home anchor、院子/建屋设 home；
- M4：混合策略真正上线（`policy.json` + PolicyRuntime，只接管 survive）；
- M3：familiarity 关系量化；
- 观测：trace-stats 死亡指标、longrun-report、audit-diff、/dshmc stats。

## 剩余（2026-12-02 19:15 更新）

0. **M1 审计 #2**：MCS 19:05 部署后因一次误杀于 19:25 重启；**新 2h 窗口约 21:47 出数**；测试服 e2e 65/65 已过。
1. **M6.1 S 模式完整版**：MVP 已完成（`tools/selfhost.mjs` + selfhost test PASS）；补 LAN/权限/多存档。
2. **M6.2 客户端 mod 通道**：桥/单账号骨架已落地（`client-bot-bridge` + `yggdrasil`）；待真实客户端单账号验收、多账号/公共服需你提供账号与许可。
3. **M6.4b**：完整 Goals/状态机/记忆迁移。
- M5 真人盲评降级为 **optional**；主口径改为客观世界指标（死亡/卡死/成功率/资源/回复率）。

## 历史（旧）

1. **M1 审计 #2**：最终 2 小时窗口（首轮 #1：45 次死亡）；用 `node tools/audit-diff.mjs --before <首轮> --after <本轮>` 对比死亡数，达标即 M1 ✅。
2. **M5 真人盲评**：已降级 optional（见上；`eval-sheet --score` 仍可用）。

## 验证入口

```bash
node tools/e2e.mjs --quick --fresh   # L1 8 场景
node tools/e2e.mjs --fresh           # L2 65/71 场景
node tools/trace-stats.mjs --dir P:\MCS\dshmc\trace\world --last-min 120   # 长跑指标
node tools/eval-sheet.mjs --score verdicts.jsonl --dir docs/eval            # 盲评统计（optional）
```
