# mlp-gpu — raw-input → 底层控制 MLP（离线 PyTorch，优先 Intel XPU）

**定位：只离线训练，不进游戏运行时。** 游戏内是 Java（`mc-mod`），训练在 Python；
两者之间只通过一个 `model.json` 通信。没有 Python 依赖进入 Minecraft，也没有自动下载。

```
客户端 InputRecorder（Java）            tools/mlp-gpu/train.py（Python，离线）
  <gameDir>/dshmc/raw-input/<world>/*.jsonl ──► 训练 ──► .data/mlp/raw-model.json
                                                          │
                                                    Java 推理（后续 A 类任务读取）
```

## 1. 环境（本机实测）

| 项 | 值 |
| --- | --- |
| Python | 3.14.6 |
| torch | 2.14.1+xpu（`torch.xpu.is_available() == True`） |
| GPU | Intel(R) Arc(TM) B580 Graphics（11875 MB） |
| 设备探测 | `python -c "import torch;print(torch.__version__, torch.xpu.is_available())"` |

**隔离 / 离线原则：**

- 脚本只 import `torch`（+ 标准库），不需要 torchvision / datasets / huggingface。
- **不会自动下载**任何东西（数据、预训练权重、依赖都不会）；`--selftest` 用内置合成数据。
- 建议用独立 venv（可选）：

  ```powershell
  python -m venv .data/venv-mlp
  .data\venv-mlp\Scripts\python.exe -m pip install --no-index --find-links <本地 wheel 目录> torch==2.14.1
  .data\venv-mlp\Scripts\python.exe tools\mlp-gpu\train.py --selftest
  ```

  没网时用离线 wheel / 本机已装好的 Python 环境，不要在这里 `pip install` 联网包。

## 2. 数据来源与 schema v1

由客户端 mod 采集（`com.dshmc.input.InputRecorder`）：进游戏按 **F9 → 调试 → 原始输入采集** 开启，写 `config/dshmc.json` 的 `debug.recordInput`；`-Ddshmc.recordInput=true` 仅作自动化覆盖。
每 tick 一行 JSONL → `<gameDir>/dshmc/raw-input/<world>/input-<yyyyMMdd-HH>.jsonl`。

一行（语义见 Java 类头注释）：

```json
{"v":1,"t":1733300000000,"tick":1200,"dim":"minecraft:overworld",
 "input":{"forward":true,"back":false,"left":false,"right":false,"jump":false,
          "sprint":true,"sneak":false,"attack":false,"use":false,
          "hotbar":0,"hotbarKey":-1,"yawDelta":0.42,"pitchDelta":-0.1,
          "impulseForward":1.0,"impulseLeft":0.0},
 "prev":{ "...同 input（上一帧）..." },
 "obs":{"pos":[10.5,64.0,-3.2],"rotYaw":87.3,"rotPitch":12.5,"vel":[0,0,0.28],
        "onGround":true,"inWater":false,"onFire":false,
        "hp":20.0,"maxHp":20.0,"food":18,"saturation":5.0,"air":300,"maxAir":300,
        "inv":{"total":22,"empty":12,"food":3,"logs":6,"stone":10,"torch":2},
        "blocks":{"below":"minecraft:stone","above":"minecraft:air",
                  "log":{"d":8.2,"yaw":-30.0},"...":{}},
        "entities":{"hostile":{"d":9.1,"yaw":15.0,"count":1},"...":{}},
        "dayTime":6000,"raining":false,"light":{"block":0,"sky":15}}}
```

- `input` = 本 tick 真实按键 / 鼠标视角增量 / 快捷栏（**训练目标**）。
- `prev` = 上一 tick 的 `input`（作为特征；行为克隆的“惯性”）。
- `obs` = 本 tick 观察。方块/实体扫描在客户端做了节流（方块 1s、实体 4Hz），其余每 tick。
- 采集端有 4096 行队列 + daemon 写盘线程，**不阻塞客户端 tick**；队列满丢新行并计数。

## 3. 训练

```powershell
# 合成数据跑通全流程（写 JSONL → 用真实数据路径读回 → 训练 → 导出 + 阈值断言）
python tools\mlp-gpu\train.py --selftest --out .data\mlp\raw-model.json

# 真实采集数据（跑几小时真人游戏后再训）
python tools\mlp-gpu\train.py --dir "<gameDir>\dshmc\raw-input" --out .data\mlp\raw-model.json `
  --epochs 40 --hidden 64 --lr 0.001 --batch 256
```

参数：`--selftest / --dir / --out / --epochs / --hidden / --lr / --batch / --split /
--max-samples / --seed / --device(auto|cpu|xpu) / --selftest-samples / --dump-raw`。

- **时间切分**：按文件/行顺序（= 时间）前 80% 训练、后 20% 验证，绝不随机切。
- **归一化**：只用训练集 min/max；常量特征 span<1e-9 视为 1（Java 侧规则相同）。
- 网络：1 隐藏层 ReLU MLP。输入 82 维（见 `featureKeys`），输出 20 维混合头：
  - `[0:9]` 二值（sigmoid）：forward/back/left/right/jump/sprint/sneak/attack/use
  - `[9:11]` 回归：yaw_delta / pitch_delta（度，训练目标 /10）
  - `[11:20]` 9 类 softmax：hotbar 槽位
- loss = BCE(9 二值) + 0.5·MSE(2 回归) + 0.5·CE(hotbar)；Adam，best-on-val 保存。

## 4. 导出格式（Java/Gson 可直接读）

```json
{"v":1,"kind":"raw-input-mlp","schema":"raw-input-v1","createdAt":"...","source":"selftest|目录",
 "featureKeys":["prev.forward", "...", 82 个],
 "labels":["forward","back","left","right","jump","sprint","sneak","attack","use",
           "yaw_delta","pitch_delta","hotbar"],
 "head":{"binary":[...9],"regression":[{"name":"yaw_delta","scale":10.0},{"name":"pitch_delta","scale":10.0}],
         "hotbar":{"classes":9},"offsets":{"binary":0,"regression":9,"hotbar":11},"outDim":20},
 "hidden":64,
 "norm":{"min":[82 个],"max":[82 个]},
 "W1":[[hidden×82]],"b1":[hidden],"W2":[[20×hidden]],"b2":[20],
 "metrics":{...}}
```

Java 推理步骤（后续 `mlp/RawInputPolicy` 按此实现）：

1. 用 `featureKeys` 规定的顺序把 `prev/obs` 拼成 `x[82]`；
2. `xn[i] = (x[i] - norm.min[i]) / (norm.max[i] - norm.min[i])`，当 `max-min < 1e-9` 时 `xn[i]=0`；
3. `h = relu(W1·xn + b1)`；`out = W2·h + b2`；
4. `out[0:9] > 0` → 9 个二值控制；`out[9:11] × regression[i].scale` → yaw/pitch 增量（度）；
   `argmax(out[11:20])` → hotbar 槽位。

`metrics` 里带设备证据（`device.deviceName`、`torch`、`xpuAvailable`、`totalMemMB`）、
耗时和 train/val 指标，便于对照。

## 5. 与 C# 训练器的关系

| 项 | `tools/mlp-cs`（C#/.NET 11，保留） | `tools/mlp-gpu`（本目录，新增） |
| --- | --- | --- |
| 算力 | CPU 多线程（`Parallel.For`） | GPU（Intel XPU / PyTorch） |
| 数据 | trace 的 decision(feature) + result | raw-input（真人原始输入→观察） |
| 任务 | 状态 → 6 类基本动作（宏观） | 原始输入 + 观察 → 底层控制（微观） |
| 输出 | 单 softmax 头 `model.json` | 混合头 `raw-model.json` |

两者并存：C# 是 CPU 对照基线，Python/XPU 是走向“原始输入→底层控制”的 GPU 路径。
**不使用 TorchSharp 作为 GPU 方案**：它绑定 libtorch，而上游 libtorch 已不再提供
Intel XPU 后端；本机 Arc B580 只能靠 `torch==2.14.1+xpu` 这条 Python 通道。
Java 侧只做前向推理（纯 Java 加载 `model.json`），不引入任何 Python 运行时。

## 6. 已知限制 / 风险

- **目前只有合成数据**：真实数据需真人开 **F9 → 调试 → 原始输入采集** 游玩采集（无需 Java 参数）；
  合成 selftest 只证明管线/格式/GPU 可用，不代表游戏行为质量。
- **schema 漂移**：`InputRecorder` 字段和本脚本 `feature_keys()` 必须同步改；
  Python 对缺字段宽容（补 0），但训练前应看 `badRows`，别静默训出废模型。
- **视角增量语义**：`yawDelta/pitchDelta` 是“两次记录 tick 之间的朝向变化”（度，规约到 ±180），
  不是原始鼠标像素；受灵敏度/帧率影响，跨玩家/跨设置混合训练前要考虑归一。
- **方块/实体观察是节流缓存**：方块 1s、实体 4Hz；训练数据里的“瞬时”信息有限。
- **hotbar 目标是选中槽位**：不是原始按键；`hotbarKey` 另外记录了按键，便于以后改标签。
- 队列/写盘极端情况（磁盘卡死）会丢行并计入 `dropped`，不会阻塞游戏。
- 训练只做离线权重导出；**不做部署**，也不改游戏内配置。
