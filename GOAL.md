# GOAL — MC_DSH 当前会话目标

> 用户 2026-12-04 设定：**把 plan 和 roadmap 设置为目标**。
> 本文件是会话目标的权威入口；自动轮次按这里的优先级继续，不再把“设置目标”本身当成新一轮任务。

## 目标

按 [docs/ROADMAP.md](docs/ROADMAP.md)（2026-12-03 修正版）推进 MC_DSH，并以**世界真相 + 可复现测试**验收：

```
P0  M1 生存收口
P1  M7 MLP + 100 bot（资源链/社交/反馈，v1 只观察）
P1.5 M8 游戏内控制台
P2  M6 Java Body Contract / M6.4b 完整迁移
持续 M5 客观指标
```

## 计划来源

- [docs/ROADMAP.md](docs/ROADMAP.md)：里程碑与退出条件；
- [docs/ROADMAP_STATUS_261202.md](docs/ROADMAP_STATUS_261202.md)：当前状态一页总览；
- [docs/NEXT_STEPS.md](docs/NEXT_STEPS.md)：技术细节与每项怎么做；
- 2026-12-03 已批准计划：**运行时全嵌入 Java mod**；Mineflayer 冻结 LEGACY；MLP 训练本机 GPU 离线、Java 推理；100 bot 用服务端假玩家。

## 当前状态（2026-12-04）

| 里程碑 | 状态 | 下一步 |
| --- | --- | --- |
| M1 生存自足 | ⏳ 审计 #5 进行中（00:41–02:41） | 12 分钟初检：死亡 0、no-path 3、自主 100%、behavior-bench 全达标；已部署 groundYAt/low_food_hunt/死亡归因 |
| M7 MLP + 100 bot | ⏸ 100 bot 暂时清场 | 资源链、换武器、打猎、/kill 重建、四类指标（含 global.resources）、空手 use 过滤均已验证；审计后重新 spawn |
| M8 游戏内控制台 | 🚧 原型通过 | `/dshmc menu` 31 项 + F9；真实客户端点击验收 |
| M6 Java Body | 🔄 重构中 | M6.4b 完整 Goals/记忆迁移；C 模式公共服待账号/许可 |
| M5 客观指标 | ✅ 持续 | behavior-bench/audit；盲评 optional |

## 已知未做

- 100 bot 还没有 A* 绕障、建造、完整防御/食物链；复杂地形靠卡住自救。
- raw-input 训练仍主要用合成数据；真人数据要 F9 → 调试 → 原始输入采集。
- M1 的 2h 存活审计正在跑（审计 #5）；结束后按行为记分卡判定。
- C 模式公共服需要管理员许可与账号。

## 验收原则

1. 每个能力 = 自检/指标 + `docs/DSH/` 记录 + `AGENTS.md` 更新；
2. 先测试再宣称；不以“看着像”代替世界真相；
3. 100 bot 指标只观察，不接 reward；
4. MCS 改动/重启先确认；测试服优先。
