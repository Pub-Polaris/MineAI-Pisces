# ROADMAP 当前状态（2026-12-03 22:20）

> 给用户的一页总览：每个里程碑现在到哪、证据在哪、还剩什么。详细路线见 `docs/ROADMAP.md`。
> 当前会话目标见根目录 [`GOAL.md`](../GOAL.md)（2026-12-04 起）。

## 里程碑总表

| 里程碑 | 状态 | 关键证据 |
| --- | --- | --- |
| M0 地基 | ✅ | 73 个自检场景；三层测试（L0/L1/L2）；世界快照回滚 |
| M0.5 基础层 | ✅ | Schedule / Exploration / FallProbe / WallProbe；trace-train / eval-run fixture |
| M1 生存自足 | ⏳ **审计 #5 进行中（00:41–02:41）** | 12min 初检：death 0 / no-path 3 / behavior-bench 全达标；等 2h 收口 |
| M2 日常与目标 | ✅（建造改手动） | 探索、整理、骑猪/骑船、24h 动机、自主决策 100%；**自动盖屋/围庇护所已按用户口径移除**，夜间跟随人+插火把 |
| M3 关系与对话 | ✅ | 接话、多轮、跨重启记忆、回复率统计、familiarity 关系量化 |
| M4 学习闭环 | ✅（仅 survive 混合） | 混合策略过门禁并上线：rule+survive 用模型，acc 97.9% / macroF1 73.4% > 规则 60.9%；线上 basis rule 96%/policy 4% |
| M6 全能形态（C/S） | 🔄 **2026-12-03 重构：Java Body Contract 嵌入 mod** | JS Mineflayer/Body Contract 冻结为 LEGACY；S 模式 MVP 保留；公共服 C 模式待 Java 真客户端/协议库；M6.4b 待做 |
| M7 MLP + 100 bot | 🚧 **原型通过** | PyTorch XPU 训练器；Java MlpPolicy/Body/Swarm；100 bots 登录 + nofreeze maxGap=64ms；四类指标只观察、不接 reward；正式 raw-input 数据待采 |
| M8 游戏内控制台 | 🚧 **原型通过** | `/dshmc menu` 31 个可点击项 RCON 冒烟；F9 客户端 GUI 扩展 |
| M5 像人评估 | ✅ **改为客观指标（盲评 optional）** | 用 trace/audit 的死亡、卡死、动作成功率、资源增量、聊天回复率等世界真相指标；真人盲评降级为可选，理由：MC 玩家行为多样、人类评价噪声大（用户 2026-12-02） |

## 本轮之后新增（相对 roadmap 文档）

- 生存修复：溺水自救、死亡循环（重生无敌+撤离）、石剑、点灯、home anchor、院子/建屋设 home；
- M4：混合策略真正上线（`policy.json` + PolicyRuntime，只接管 survive）；
- M3：familiarity 关系量化；
- 观测：trace-stats 死亡指标、longrun-report、audit-diff、/dshmc stats。

## 剩余（2026-12-03 22:20 更新）

1. **M7**：raw-input 采集 + PyTorch XPU 训练 + Java Body/Swarm + 100 bot 压测。
2. **M8**：`/dshmc menu` + F9 扩展。
3. **M6**：Java Body Contract 替代 JS；M6.4b 完整迁移；C 模式公共服待账号/许可。
- M5 真人盲评降级为 **optional**；主口径改为客观世界指标（死亡/卡死/成功率/资源/回复率）。

## 历史（旧）

1. **M1 审计 #2**：最终 2 小时窗口（首轮 #1：45 次死亡）；用 `node tools/audit-diff.mjs --before <首轮> --after <本轮>` 对比死亡数，达标即 M1 ✅。
2. **M5 真人盲评**：已降级 optional（见上；`eval-sheet --score` 仍可用）。

## 验证入口

```bash
node tools/e2e.mjs --quick --fresh   # L1 8 场景
node tools/e2e.mjs --fresh           # L2 67/73 场景（默认 67）
node tools/trace-stats.mjs --dir P:\MCS\dshmc\trace\world --last-min 120   # 长跑指标
node tools/eval-sheet.mjs --score verdicts.jsonl --dir docs/eval            # 盲评统计（optional）
```
