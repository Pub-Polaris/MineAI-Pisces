# 文档索引

> 这里记录**怎么想、怎么跑、怎么验、为什么这么改**。会话过程与交接见仓库根的 `HANDOFF.md`。
> 组织方式参照 `E:\工程文件\TiisuMahjong\NET\docs`：主题文档放根，agent 当轮的
> 设计/排查记录放 `DSH/`，文件名带日期。

## 长期主张（先读这份）

| 文档 | 一句话 |
| --- | --- |
| [THESIS.md](THESIS.md) | MC 的本质、为什么目标不该是打龙、HLE 式世界知识为何"必要不充分"、人味定义、沙盒=AGI 实验场的正反两面、三种项目定位 |
| [KNOWLEDGE.md](KNOWLEDGE.md) | 三类知识（规则 / 世界 / 情境）、来源与存法、L2 叫醒协议、`basis` |
| [EVAL.md](EVAL.md) | MC-HLE：专家情境题 + 三档盲评，怎么判断"更像人" |
| [TRACE.md](TRACE.md) | 策略语料 schema v1（decision/result/event/beat，含 `basis`）——先定 schema 再写代码 |
| [LEARNING_LOOP.md](LEARNING_LOOP.md) | 学习闭环（P5）设计稿：状态编码/世界模型/技能库/行为克隆 + 数据集最小落地 |

## 评估\n\n| 文档 | 一句话 |\n| --- | --- |\n| [EVAL.md](EVAL.md) | MC-HLE：专家情境题 + 三档盲评（规范） |\n| [eval/README.md](eval/README.md) | 题集 v0（5 题）+ 专家答案草稿 + 首批评分 |\n\n## 工程文档

| 文档 | 一句话 |
| --- | --- |
| [KERNEL_BOUNDARY.md](KERNEL_BOUNDARY.md) | 内核/手/工具边界：DSH 只做身体，领域逻辑外置；改动足迹与绞杀清单 |
| [ARCHITECTURE.md](ARCHITECTURE.md) | 分层与模块边界：server / client / brain / bridge，各跑在哪一侧 |
| [TESTING.md](TESTING.md) | 验证矩阵：每个判据由哪条命令证明，失败看哪个日志 |
| [TESTSERVER.md](TESTSERVER.md) | headless NeoForge 测试服 / MCS 替换：安装源、端口、属性、重置 |
| [PROTOCOL.md](PROTOCOL.md) | 契约：服务端 HTTP 桥、`SELFTEST` marker、配置键、system property |
| [ROADMAP.md](ROADMAP.md) | 路线图：M0 地基 → M1 生存自足 → M2 日常 → M3 关系对话 → M4 学习闭环 → M5 像人评估 |
| [NEXT_STEPS.md](NEXT_STEPS.md) | 下一步技术细节（2026-11-30）：爬坑 / 农场循环 / 下矿 / 说话进阶 / 学习闭环 / 观测 |

## 每轮记录（DSH/）

| 文档 | 一句话 |
| --- | --- |
| [DSH/思路_261129.md](DSH/思路_261129.md) | 用户口述：先记录策略再教、HLE 式世界知识、深度思考（不是判据） |
| [DSH/计划_261129.md](DSH/计划_261129.md) | 本轮计划与用户裁定（范围 / 验证方式 / 目标） |
| [DSH/测试服搭建_261129.md](DSH/测试服搭建_261129.md) | 测试服安装过程、镜像、坑；MCS 替换实录 |
| [DSH/输入延迟_261129.md](DSH/输入延迟_261129.md) | 「按键要按住一两秒」的证据链与 A* 预算修复 |
| [DSH/拾取链_261129.md](DSH/拾取链_261129.md) | 「挖到了但背包是 0」的证据链、根因、修复 |
| [DSH/合成链_261129.md](DSH/合成链_261129.md) | 只有一个原木时做不出工作台：缺的是合成依赖链 |
| [DSH/反射动作_261129.md](DSH/反射动作_261129.md) | FLEE/MOVE_AWAY/SURFACE 在服务端没实现 → 濒死时每 500ms 空转 |
| [DSH/重生_261129.md](DSH/重生_261129.md) | 服务端没有自动重生：hp=0 时决策机还在空转 |
| [DSH/生存修复_261201.md](DSH/生存修复_261201.md) | 溺水/死亡循环的修复记录与部署后观测（respawn 0、policy 4%） |
| [DSH/关系量化_261202.md](DSH/关系量化_261202.md) | 熟悉度 familiarity（回复计数，跨重启；talk-persist 断言） |
| [DSH/点灯_261202.md](DSH/点灯_261202.md) | 夜里给家里点火把（HomeLight，自检 home-light） |
| [DSH/家锚点_261201.md](DSH/家锚点_261201.md) | home anchor 初始化/设置与 return_home 的意义（自检 home-anchor） |
| [DSH/策略上线_261201.md](DSH/策略上线_261201.md) | M4 混合策略：PolicyRuntime 只接管 survive（白名单/可关/回退） |
| [DSH/库存_261201.md](DSH/库存_261201.md) | `/dshmc stock` 与 M1 家里库存的可观测入口（自检 home-stock） |
| [DSH/战斗与基地_261202.md](DSH/战斗与基地_261202.md) | 攻击冷却/武器选择 + 露天基地（大箱子/熔炉/床/工作台/篝火） |
| [DSH/火把与跟随_261202.md](DSH/火把与跟随_261202.md) | 火把安全区（曼哈顿半径 13/地面 12）+ 跟随人类；不自动建设 |
| [DSH/自主建造_261202.md](DSH/自主建造_261202.md) | 白天材料够时自己盖小屋（maintenance:build-home，自检 auto-build） |
| [DSH/院子_261201.md](DSH/院子_261201.md) | 建造扩展：5×5 围墙 + 门洞（YardBuilder，自检 yard） |
| [DSH/动机24h_261201.md](DSH/动机24h_261201.md) | 长期动机：24 小时前的执念存盘重载后仍被动机层采用（自检 motive-24h） |
| [DSH/对话记忆_261201.md](DSH/对话记忆_261201.md) | 多轮对话：最近 6 条进 prompt，自检 talk-memory |
| [DSH/整理_261201.md](DSH/整理_261201.md) | 整理状态机：找箱→走过去→按保留量存，自检 tidy |
| [DSH/阶梯矿道_261201.md](DSH/阶梯矿道_261201.md) | 阶梯矿道：脚下矿先挖台阶下去，digDownOne + 到点判定修正 |
| [DSH/探索_261201.md](DSH/探索_261201.md) | 探索未知：visited 驱动闲逛方向 + exploreUnknown + 自检 |
| [DSH/基础层_261201.md](DSH/基础层_261201.md) | 日程 Schedule / 探索记忆 / 搭桥下台阶原语 / 学习与评估管线（基础层批次） |
| [DSH/感知_261201.md](DSH/感知_261201.md) | 墙面 16 条射线探针（独立线程）+ 坠落伤害感知 A*（用户方案） |
| [DSH/避难所_261201.md](DSH/避难所_261201.md) | 夜里把自己围起来：49 次死亡/40 分钟的修复 + 长跑审计 |
| [DSH/观测增强_261201.md](DSH/观测增强_261201.md) | trace 统计增强（攻击/卡死/昼夜/JSON）+ trace-dataset + fixture 自测 |
| [DSH/接话_261130.md](DSH/接话_261130.md) | 听聊天、被点名/问句才回；reply 开关 |
| [DSH/陪伴第三课_说话_261130.md](DSH/陪伴第三课_说话_261130.md) | 供应商预设+双协议（含 Unsloth /v1/responses）；语音/冷却/去重 |
| [DSH/骑乘_261130.md](DSH/骑乘_261130.md) | 骑猪/马/船：服务端无输入包，只能直接驱动坐骑 |
| [DSH/下矿_261130.md](DSH/下矿_261130.md) | 找矿/挖/火把/回起点；raw_iron、自检暂停脑、清残留矿 |
| [DSH/农场循环_261130.md](DSH/农场循环_261130.md) | 收完补种 / 田地记忆 / 每日巡视 / 面包 |
| [DSH/爬坑_261130.md](DSH/爬坑_261130.md) | 掉坑自救：跳→空中放块→再跳；放块窗口/测试坑别挖穿世界 |
| [DSH/夜间与散步修复_261130.md](DSH/夜间与散步修复_261130.md) | 夜间语料审计：散步/攻击/挖矿/自检留坑 |
| [DSH/种田_261129.md](DSH/种田_261129.md) | 3×3 小麦田：锄地/水/播种/骨粉/收割 |
| [DSH/盖屋_261129.md](DSH/盖屋_261129.md) | 5×5 小屋：备料/清地/逐块放/门/屋顶/设家 |
| [DSH/陪伴第二课_261129.md](DSH/陪伴第二课_261129.md) | 跟随/陪坐/分享 + shared 记忆 |
| [DSH/陪伴第一课_261129.md](DSH/陪伴第一课_261129.md) | 注意/记忆/自主：social 决策与记忆（不说话） |
| [DSH/方块交互_261129.md](DSH/方块交互_261129.md) | 通用右键/穿门/睡觉跳夜；自检 use/sleep/door-walk |
| [DSH/动机退避_261129.md](DSH/动机退避_261129.md) | 动机也吃退避：10s→120s 按目标到期 |
| [M5_盲评怎么做.md](M5_盲评怎么做.md) | 真人盲评 3 步：填 blind-sheet 0/1/2 → JSONL → eval-sheet --score |
| [DSH/全能形态_261202.md](DSH/全能形态_261202.md) | M6：C 模式（连外部服当真玩家）+ S 模式（自建服/本地存档）+ Body Contract |
| [DSH/MLP与100bot_261203.md](DSH/MLP与100bot_261203.md) | MLP 基本动作 + 100 bot（GPU 训练 / Java 身体 / 指标只观察） |
| [DSH/嵌入mod_261203.md](DSH/嵌入mod_261203.md) | 运行时全嵌入 Java mod；Mineflayer 冻结；GUI/LLM/100 bot |
| [DSH/GameBot依赖链_261202.md](DSH/GameBot依赖链_261202.md) | GameBot/Minaret 依赖链工程分析：每个节点对我们的正向/反向作用、接入路径与风险 |
| [DSH/MC源码_1.21.1.md](DSH/MC源码_1.21.1.md) | 反编译 1.21.1 jar：Vineflower 工具、苦力怕刷怪/睡眠/背包槽位的代码核对 |
| [DSH/测试分层_261129.md](DSH/测试分层_261129.md) | 三层测试 / 世界快照与回滚 / 状态泄漏修复 |
| [ALIGNMENT.md](ALIGNMENT.md) | 四根柱子（地基/理解/学习/陪伴）+ HID 映射 + 颗粒度约定 |
| [DSH/跑与视线_261129.md](DSH/跑与视线_261129.md) | 跑/自由视线 + 转圈根因（yaw 累加）+ 真人采集器 |
| [eval/score-usage.md](eval/score-usage.md) | 评分器用法（v0–v3 基线） |
| [DSH/MCP与CI_261129.md](DSH/MCP与CI_261129.md) | MCP server / CI / F1 执行恢复 / A3 目标承诺 |
| [DSH/v3测量_261129.md](DSH/v3测量_261129.md) | v3：像人率 71%；低血进食生效，剩执行失败 |
| [DSH/寻路危险代价_261129.md](DSH/寻路危险代价_261129.md) | 对齐原版 mob malus：轻危险绕行 +0.5 格；岩浆必须搭桥 |
| [DSH/低血进食_261129.md](DSH/低血进食_261129.md) | A4：hp<10 有食物先吃；顺带修掉落物在坎下 |
| [DSH/v2测量_261129.md](DSH/v2测量_261129.md) | v2 采样：夜里出门已修；暴露出「低血不吃东西」 |
| [DSH/记忆_261129.md](DSH/记忆_261129.md) | K3 最小集：死亡点/容器/资源点落盘；存箱用记忆找容器 |
| [DSH/存箱_261129.md](DSH/存箱_261129.md) | A2：背包快满先存箱；保留量与自检 store |
| [DSH/风险门槛_261129.md](DSH/风险门槛_261129.md) | A1：夜里/虚弱不开始长途任务；自检从静止开始 |
| [DSH/交互补完_261129.md](DSH/交互补完_261129.md) | 熔炼闭环/容器距离/13 项自检/语料 v1（像人率 60%） |
| [DSH/交互工具_261129.md](DSH/交互工具_261129.md) | 全部交互动作：决策/指令/HTTP 三条入口 + 实测 |
| [DSH/语料切片与题集_261129.md](DSH/语料切片与题集_261129.md) | 语料→episode→MC-HLE 题集；第一条像人率基线 20% |
| [DSH/动机层与trace_261129.md](DSH/动机层与trace_261129.md) | 动机层（anchor/code/obsession）与策略语料落盘 |
| [DSH/探索_261129.md](DSH/探索_261129.md) | 附近没资源就原地空转；顺带修掉"拾取被旧路径带走" |
| [DSH/假玩家tick链_261129.md](DSH/假玩家tick链_261129.md) | 假玩家缺 `Player.tick`/`aiStep`：原版拾取/回血全不跑，补 `doTick()` |
| [DSH/服务端类加载审计_261129.md](DSH/服务端类加载审计_261129.md) | 专用服上哪些类会被加载、client-only 引用怎么处理 |

## 归档（LEGACY，勿参考）

旧"客户端桥 + DSH 插件驱动"时代的文档，已作废，仅留作历史：

| 文档 | 说明 |
| --- | --- |
| [_archive/LEGACY-mc-player-README.md](_archive/LEGACY-mc-player-README.md) | 旧 `dsh-plugin-mc-player` 插件说明（已停用） |
| [_archive/LEGACY-dsh-mc-agent-README.md](_archive/LEGACY-dsh-mc-agent-README.md) | 早期参考架构 |
