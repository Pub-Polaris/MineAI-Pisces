#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""raw-input → 底层控制 的 MLP 离线训练器（PyTorch，优先 Intel XPU）。

数据来源：客户端 mod 的 `com.dshmc.input.InputRecorder`
（`<gameDir>/dshmc/raw-input/<world>/*.jsonl`，schema v1）。
训练 **只离线**：本脚本不进游戏运行时，也不负责部署；Java 侧只读导出的 model.json。

输出 model.json（Java/Gson 可读）：
    {v, kind, schema, featureKeys, labels, head, hidden, norm:{min,max},
     W1, b1, W2, b2, metrics}

网络：1 隐藏层 ReLU MLP。
    输入  = prev 输入 + 当前观察（见 FEATURE_KEYS，schema 由 recorder 与这里共同约定）
    输出  = 9 个二值底层控制 + 2 个视角增量回归 + 9 类快捷栏选择（混合头）
            二值: forward/back/left/right/jump/sprint/sneak/attack/use
            回归: yaw_delta / pitch_delta（度；训练时除以 REGRESSION_SCALE，导出 scale）
            分类: hotbar 槽位 0..8
    输出顺序固定为 [9 二值][2 回归][9 hotbar]，`head.offsets` 里写明。

用法（离线；依赖只有 torch，装 torch 时不联网）：
    python tools/mlp-gpu/train.py --selftest --out .data/mlp/raw-model.json
    python tools/mlp-gpu/train.py --dir <raw-input 目录> --out .data/mlp/raw-model.json \
        --epochs 40 --hidden 64 --lr 0.001 --batch 256

注意：
  * 本脚本**不会自动下载**数据集/模型/依赖；torch 请事先离线装好（见 README）。
  * 没有真实数据时用 `--selftest`：合成记录 → 写 JSONL → 再用真实数据路径读回 →
    训练 → 导出；同时校验 schema 一致性、导出形状和指标阈值。
  * 时间切分（前 80% 训练 / 后 20% 验证），绝不随机切。
"""

from __future__ import annotations

import argparse
import json
import math
import random
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

try:
    import torch
    import torch.nn as nn
    import torch.nn.functional as F
except ImportError:  # pragma: no cover
    print("[fatal] 需要 PyTorch。本脚本不会自动下载依赖；请按 README 离线安装 torch。",
          file=sys.stderr)
    sys.exit(2)

# ─────────────────────────────── schema 常量 ───────────────────────────────

SCHEMA = "raw-input-v1"
BINARY = ["forward", "back", "left", "right", "jump", "sprint", "sneak", "attack", "use"]
REGRESSION = ["yaw_delta", "pitch_delta"]
REGRESSION_SCALE = 10.0  # 度 → 归一化目标（导出在 head.regression[].scale）
HOTBAR_CLASSES = 9
BLOCK_CATS = ["log", "planks", "stone", "ore", "water", "lava", "station", "torch"]
ENTITY_CATS = ["hostile", "player", "animal", "item"]
OUT_DIM = len(BINARY) + len(REGRESSION) + HOTBAR_CLASSES  # 20
OFF_BIN, OFF_REG, OFF_HOT = 0, len(BINARY), len(BINARY) + len(REGRESSION)

# 混合头 loss 权重（二值 / 回归 / hotbar）。回归目标已除以 REGRESSION_SCALE，
# 三者量级接近；权重只用来避免某一路主导。
W_BIN, W_REG, W_HOT = 1.0, 0.5, 0.5


def feature_keys() -> list[str]:
    """模型输入的特征键（顺序即 W1 的列顺序，Java 必须按同一顺序拼特征）。"""
    keys: list[str] = []
    for k in BINARY:
        keys.append("prev." + k)
    keys += [
        "prev.hotbar",
        "prev.hotbarKey",
        "prev.yawDelta",
        "prev.pitchDelta",
        "prev.impulseForward",
        "prev.impulseLeft",
    ]
    keys += ["obs.rotYaw", "obs.rotYawSin", "obs.rotYawCos", "obs.rotPitch"]
    keys += ["obs.velX", "obs.velY", "obs.velZ"]
    keys += ["obs.onGround", "obs.inWater", "obs.onFire"]
    keys += ["obs.hp", "obs.maxHp", "obs.food", "obs.saturation", "obs.air", "obs.maxAir"]
    keys += [
        "obs.inv.total",
        "obs.inv.empty",
        "obs.inv.food",
        "obs.inv.logs",
        "obs.inv.stone",
        "obs.inv.torch",
    ]
    for c in BLOCK_CATS:
        keys += [f"obs.blocks.{c}.d", f"obs.blocks.{c}.yawSin", f"obs.blocks.{c}.yawCos"]
    for c in ENTITY_CATS:
        keys += [
            f"obs.entities.{c}.d",
            f"obs.entities.{c}.yawSin",
            f"obs.entities.{c}.yawCos",
            f"obs.entities.{c}.count",
        ]
    keys += [
        "obs.dayTimeSin",
        "obs.dayTimeCos",
        "obs.raining",
        "obs.light.block",
        "obs.light.sky",
    ]
    return keys


FEATURE_KEYS = feature_keys()
DEFAULT_FEATURE_COUNT = len(FEATURE_KEYS)


# ─────────────────────────────── 记录 → 数值 ───────────────────────────────


def _num(v, default: float = 0.0) -> float:
    """宽容取数：缺字段/None/坏值 → default（真实数据字段漂移时退化成 0 而不是崩）。"""
    try:
        if v is None:
            return default
        f = float(v)
        return f if math.isfinite(f) else default
    except (TypeError, ValueError):
        return default


def _bool(v) -> float:
    return 1.0 if v else 0.0


def _wrap_deg(v: float) -> float:
    v = math.fmod(v, 360.0)
    if v > 180.0:
        v -= 360.0
    if v <= -180.0:
        v += 360.0
    return v


def flatten_values(rec: dict) -> list[float]:
    """一条 raw-input 记录 → 固定顺序的特征向量（长度 == len(FEATURE_KEYS)）。"""
    prev = rec.get("prev") or {}
    obs = rec.get("obs") or {}
    out: list[float] = []

    for k in BINARY:
        out.append(_bool(prev.get(k)))
    out.append(_num(prev.get("hotbar")))
    out.append(_num(prev.get("hotbarKey"), -1.0))
    out.append(_num(prev.get("yawDelta")))
    out.append(_num(prev.get("pitchDelta")))
    out.append(_num(prev.get("impulseForward")))
    out.append(_num(prev.get("impulseLeft")))

    yaw = _wrap_deg(_num(obs.get("rotYaw")))
    out += [yaw, math.sin(math.radians(yaw)), math.cos(math.radians(yaw)),
            _num(obs.get("rotPitch"))]

    vel = obs.get("vel") or [0, 0, 0]
    vel = list(vel) + [0, 0, 0]
    out += [_num(vel[0]), _num(vel[1]), _num(vel[2])]
    out += [_bool(obs.get("onGround")), _bool(obs.get("inWater")), _bool(obs.get("onFire"))]
    out += [
        _num(obs.get("hp")),
        _num(obs.get("maxHp"), 20.0),
        _num(obs.get("food")),
        _num(obs.get("saturation")),
        _num(obs.get("air")),
        _num(obs.get("maxAir"), 300.0),
    ]

    inv = obs.get("inv") or {}
    out += [_num(inv.get(k)) for k in ("total", "empty", "food", "logs", "stone", "torch")]

    blocks = obs.get("blocks") or {}
    for c in BLOCK_CATS:
        b = blocks.get(c) or {}
        d = _num(b.get("d"), -1.0)
        y = _num(b.get("yaw")) if d >= 0 else 0.0
        out += [d, math.sin(math.radians(y)), math.cos(math.radians(y))]

    ents = obs.get("entities") or {}
    for c in ENTITY_CATS:
        e = ents.get(c) or {}
        d = _num(e.get("d"), -1.0)
        y = _num(e.get("yaw")) if d >= 0 else 0.0
        out += [d, math.sin(math.radians(y)), math.cos(math.radians(y)), _num(e.get("count"))]

    day = _num(obs.get("dayTime")) % 24000.0
    ang = math.radians(day / 24000.0 * 360.0)
    light = obs.get("light") or {}
    out += [
        math.sin(ang),
        math.cos(ang),
        _bool(obs.get("raining")),
        _num(light.get("block")),
        _num(light.get("sky")),
    ]

    if len(out) != DEFAULT_FEATURE_COUNT:  # 防御：schema 改了一半
        raise ValueError(f"feature 长度 {len(out)} != {DEFAULT_FEATURE_COUNT}")
    return out


def target_values(rec: dict):
    """一条记录 → (9 二值, 2 回归[度], hotbar 类别)。目标是 **本 tick 的 input**。"""
    inp = rec.get("input") or {}
    ybin = [_bool(inp.get(k)) for k in BINARY]
    yreg = [_num(inp.get("yawDelta")), _num(inp.get("pitchDelta"))]
    hot = int(_num(inp.get("hotbar")))
    hot = max(0, min(HOTBAR_CLASSES - 1, hot))
    return ybin, yreg, hot


# ─────────────────────────────── 读盘 ───────────────────────────────


def iter_jsonl_files(path: Path) -> list[Path]:
    if path.is_file():
        return [path]
    if not path.is_dir():
        return []
    return sorted(path.rglob("*.jsonl"))


def load_records(path: Path, max_samples: int, verbose: bool = True):
    """按文件/行顺序读全部记录（= 时间顺序），只保留最近 max_samples 条。

    返回 (records, stats)。坏行/缺 input|obs 的记录计入 badRows 并跳过。
    """
    files = iter_jsonl_files(path)
    stats = {"files": len(files), "rowsRead": 0, "badRows": 0}
    records: list[dict] = []
    for f in files:
        try:
            with f.open("r", encoding="utf-8") as fh:
                for line in fh:
                    line = line.strip()
                    if not line:
                        continue
                    stats["rowsRead"] += 1
                    try:
                        rec = json.loads(line)
                    except json.JSONDecodeError:
                        stats["badRows"] += 1
                        continue
                    if not isinstance(rec, dict) or "input" not in rec or "obs" not in rec:
                        stats["badRows"] += 1
                        continue
                    records.append(rec)
                    if len(records) > max_samples:
                        records.pop(0)
        except OSError as e:
            print(f"[warn] 读不了 {f}：{e}", file=sys.stderr)
    if verbose:
        print(f"[data] {path} → {stats['files']} 个 jsonl，{stats['rowsRead']} 行，"
              f"坏行 {stats['badRows']}，可用 {len(records)}")
    return records, stats


def build_matrix(records: list[dict]):
    """records → 特征/目标张量（CPU float32/long）。返回 (X, Ybin, Yreg, Yhot, bad)。"""
    feats: list[list[float]] = []
    ybins: list[list[float]] = []
    yregs: list[list[float]] = []
    hots: list[int] = []
    bad = 0
    for rec in records:
        try:
            f = flatten_values(rec)
            yb, yr, yh = target_values(rec)
        except (TypeError, ValueError, KeyError):
            bad += 1
            continue
        feats.append(f)
        ybins.append(yb)
        yregs.append(yr)
        hots.append(yh)
    if not feats:
        raise SystemExit("[fatal] 没有可用样本（检查 raw-input 目录）")
    X = torch.tensor(feats, dtype=torch.float32)
    Ybin = torch.tensor(ybins, dtype=torch.float32)
    Yreg = torch.tensor(yregs, dtype=torch.float32)
    Yhot = torch.tensor(hots, dtype=torch.long)
    return X, Ybin, Yreg, Yhot, bad


# ─────────────────────────────── 模型 / 训练 ───────────────────────────────


class MLP(nn.Module):
    def __init__(self, in_dim: int, hidden: int, out_dim: int = OUT_DIM):
        super().__init__()
        self.fc1 = nn.Linear(in_dim, hidden)
        self.fc2 = nn.Linear(hidden, out_dim)

    def forward(self, x):
        return self.fc2(torch.relu(self.fc1(x)))


def split_out(out: torch.Tensor):
    return out[:, OFF_BIN:OFF_REG], out[:, OFF_REG:OFF_HOT], out[:, OFF_HOT:]


def compute_loss(out, ybin, yreg, yhot):
    b = F.binary_cross_entropy_with_logits(out[:, OFF_BIN:OFF_REG], ybin)
    r = F.mse_loss(out[:, OFF_REG:OFF_HOT], yreg / REGRESSION_SCALE)
    h = F.cross_entropy(out[:, OFF_HOT:], yhot)
    return W_BIN * b + W_REG * r + W_HOT * h, (b.item(), r.item(), h.item())


def sync(device: torch.device):
    if device.type == "xpu" and hasattr(torch, "xpu"):
        torch.xpu.synchronize()
    elif device.type == "cuda":
        torch.cuda.synchronize()


@torch.no_grad()
def evaluate(model, X, Ybin, Yreg, Yhot, device, batch=8192):
    model.eval()
    outs = []
    for i in range(0, X.shape[0], batch):
        outs.append(model(X[i:i + batch]))
    out = torch.cat(outs) if len(outs) > 1 else outs[0]
    loss, parts = compute_loss(out, Ybin, Yreg, Yhot)

    key_pred = (out[:, OFF_BIN:OFF_REG] > 0).float()
    target_key = Ybin
    key_acc = (key_pred == target_key).float().mean().item()
    f1s: list[float] = []
    for k in range(len(BINARY)):
        tp = ((key_pred[:, k] == 1) & (target_key[:, k] == 1)).sum().item()
        fp = ((key_pred[:, k] == 1) & (target_key[:, k] == 0)).sum().item()
        fn = ((key_pred[:, k] == 0) & (target_key[:, k] == 1)).sum().item()
        prec = tp / (tp + fp) if tp + fp else 0.0
        rec = tp / (tp + fn) if tp + fn else 0.0
        f1s.append(2 * prec * rec / (prec + rec) if prec + rec else 0.0)
    key_f1 = sum(f1s) / len(f1s)

    pred_reg = out[:, OFF_REG:OFF_HOT] * REGRESSION_SCALE
    yaw_mae = (pred_reg[:, 0] - Yreg[:, 0]).abs().mean().item()
    pitch_mae = (pred_reg[:, 1] - Yreg[:, 1]).abs().mean().item()

    hot_pred = out[:, OFF_HOT:].argmax(dim=1)
    hot_acc = (hot_pred == Yhot).float().mean().item()

    per_key = {
        BINARY[k]: ((key_pred[:, k] == target_key[:, k]).float().mean().item())
        for k in range(len(BINARY))
    }
    return {
        "loss": round(loss.item(), 5),
        "lossParts": [round(v, 5) for v in parts],
        "keyAcc": round(key_acc, 5),
        "keyF1": round(key_f1, 5),
        "yawMAE": round(yaw_mae, 4),
        "pitchMAE": round(pitch_mae, 4),
        "hotbarAcc": round(hot_acc, 5),
        "keyAccByName": {k: round(v, 4) for k, v in per_key.items()},
    }


def pick_device(force: str):
    if force == "cpu":
        return torch.device("cpu"), {"reason": "forced cpu"}
    if force == "xpu":
        if hasattr(torch, "xpu") and torch.xpu.is_available():
            return torch.device("xpu"), {"reason": "forced xpu"}
        raise SystemExit("[fatal] --device xpu 但 torch.xpu.is_available()=False")
    if hasattr(torch, "xpu") and torch.xpu.is_available():
        return torch.device("xpu"), {"reason": "auto: xpu available"}
    if torch.cuda.is_available():
        return torch.device("cuda"), {"reason": "auto: cuda available"}
    return torch.device("cpu"), {"reason": "auto: no gpu"}


def device_evidence(device: torch.device) -> dict:
    ev = {
        "requested": device.type,
        "torch": torch.__version__,
        "xpuAvailable": bool(hasattr(torch, "xpu") and torch.xpu.is_available()),
        "cudaAvailable": bool(torch.cuda.is_available()),
    }
    try:
        if device.type == "xpu":
            ev["device"] = f"xpu:{device.index or 0}"
            ev["deviceName"] = torch.xpu.get_device_name(device)
            props = torch.xpu.get_device_properties(device)
            ev["totalMemMB"] = int(props.total_memory / (1024 * 1024))
        elif device.type == "cuda":
            ev["device"] = f"cuda:{device.index or 0}"
            ev["deviceName"] = torch.cuda.get_device_name(device)
        else:
            ev["device"] = "cpu"
            ev["deviceName"] = "cpu"
    except Exception as e:  # 设备信息拿不到不影响训练
        ev["deviceName"] = f"? ({e})"
    return ev


def train_model(X, Ybin, Yreg, Yhot, split: int, args, device: torch.device):
    """时间切分 + 训练，返回 (model, stats, best_epoch)。"""
    n = X.shape[0]
    split = max(1, min(n - 1, split))

    xmin = X[:split].min(dim=0).values
    xmax = X[:split].max(dim=0).values
    span = xmax - xmin
    # 常量特征（span<1e-9）归一化恒为 0 —— 与 Java 侧（README §4）同一规则，
    # 避免"训练时 span 当 1、推理时当 0"导致常量特征贡献不一致。
    usable = span >= 1e-9
    span_safe = torch.where(usable, span, torch.ones_like(span))
    Xn = torch.where(usable, (X - xmin) / span_safe, torch.zeros_like(X))

    Xtr = Xn[:split].to(device, non_blocking=True)
    Ybtr = Ybin[:split].to(device)
    Yrtr = Yreg[:split].to(device)
    Yhtr = Yhot[:split].to(device)
    Xva = Xn[split:].to(device)
    Ybva = Ybin[split:].to(device)
    Yrva = Yreg[split:].to(device)
    Yhva = Yhot[split:].to(device)

    torch.manual_seed(args.seed)
    model = MLP(X.shape[1], args.hidden).to(device)
    opt = torch.optim.Adam(model.parameters(), lr=args.lr)

    ntr = Xtr.shape[0]
    batch = max(1, min(args.batch, ntr))
    best_val = float("inf")
    best_epoch = 0
    best_state = None
    first_val = None

    sync(device)
    t0 = time.perf_counter()
    for epoch in range(1, args.epochs + 1):
        model.train()
        perm = torch.randperm(ntr, device=device)
        ep_loss = 0.0
        steps = 0
        for start in range(0, ntr, batch):
            idx = perm[start:start + batch]
            out = model(Xtr[idx])
            loss, _ = compute_loss(out, Ybtr[idx], Yrtr[idx], Yhtr[idx])
            opt.zero_grad(set_to_none=True)
            loss.backward()
            opt.step()
            ep_loss += loss.item()
            steps += 1
        # 验证（best-on-val 保存，防过拟合）
        model.eval()
        with torch.no_grad():
            val_loss, _ = compute_loss(model(Xva), Ybva, Yrva, Yhva)
        val_loss = val_loss.item()
        if first_val is None:
            first_val = val_loss
        if val_loss < best_val:
            best_val = val_loss
            best_epoch = epoch
            best_state = {k: v.detach().clone() for k, v in model.state_dict().items()}
        if epoch == 1 or epoch % max(1, args.epochs // 5) == 0 or epoch == args.epochs:
            print(f"[fit] epoch {epoch:>3}/{args.epochs}  trainLoss={ep_loss / max(1, steps):.4f}  "
                  f"valLoss={val_loss:.4f}  best={best_val:.4f}@{best_epoch}", flush=True)
    sync(device)
    fit_secs = time.perf_counter() - t0

    if best_state is not None:
        model.load_state_dict(best_state)
    model.eval()

    stats = {
        "split": split,
        "trainSamples": split,
        "valSamples": n - split,
        "fitSeconds": round(fit_secs, 3),
        "bestEpoch": best_epoch,
        "bestValLoss": round(best_val, 5),
        "firstValLoss": round(first_val if first_val is not None else best_val, 5),
        "featureMin": xmin,
        "featureMax": xmax,
    }
    tensors = {
        "Xtr": Xtr, "Ybtr": Ybtr, "Yrtr": Yrtr, "Yhtr": Yhtr,
        "Xva": Xva, "Ybva": Ybva, "Yrva": Yrva, "Yhva": Yhva,
    }
    return model, stats, tensors


# ─────────────────────────────── 导出 ───────────────────────────────


def _round_list(v, nd: int = 6):
    return [round(float(x), nd) for x in v]


def export_model(model, stats, args, device, ev, metrics_train, metrics_val,
                 baseline, data_stats, source: str, out_path: Path):
    W1 = model.fc1.weight.detach().cpu()  # [H, D]
    b1 = model.fc1.bias.detach().cpu()
    W2 = model.fc2.weight.detach().cpu()  # [out, H]
    b2 = model.fc2.bias.detach().cpu()

    model_json = {
        "v": 1,
        "kind": "raw-input-mlp",
        "schema": SCHEMA,
        "createdAt": datetime.now(timezone.utc).isoformat(),
        "source": source,
        "featureKeys": FEATURE_KEYS,
        # labels 是“底层控制”的名字（12 个：9 二值 + 2 回归 + hotbar 一类多选）
        "labels": BINARY + REGRESSION + ["hotbar"],
        "head": {
            "binary": BINARY,
            "regression": [
                {"name": "yaw_delta", "scale": REGRESSION_SCALE},
                {"name": "pitch_delta", "scale": REGRESSION_SCALE},
            ],
            "hotbar": {"classes": HOTBAR_CLASSES},
            "offsets": {"binary": OFF_BIN, "regression": OFF_REG, "hotbar": OFF_HOT},
            "outDim": OUT_DIM,
        },
        "hidden": args.hidden,
        "norm": {
            "min": _round_list(stats["featureMin"].tolist()),
            "max": _round_list(stats["featureMax"].tolist()),
        },
        "W1": [_round_list(row.tolist()) for row in W1],
        "b1": _round_list(b1.tolist()),
        "W2": [_round_list(row.tolist()) for row in W2],
        "b2": _round_list(b2.tolist()),
        "metrics": {
            "device": ev,
            "source": source,
            "schema": SCHEMA,
            "hidden": args.hidden,
            "outDim": OUT_DIM,
            "epochs": args.epochs,
            "lr": args.lr,
            "batch": args.batch,
            "seed": args.seed,
            "samples": stats["trainSamples"] + stats["valSamples"],
            "trainSamples": stats["trainSamples"],
            "valSamples": stats["valSamples"],
            "badRows": data_stats.get("badRows", 0),
            "rowsRead": data_stats.get("rowsRead", 0),
            "featureCount": len(FEATURE_KEYS),
            "split": stats["split"],
            "bestEpoch": stats["bestEpoch"],
            "fitSeconds": stats["fitSeconds"],
            "train": metrics_train,
            "val": metrics_val,
            "baseline": baseline,
        },
    }
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(model_json, ensure_ascii=False), encoding="utf-8")
    return model_json


# ─────────────────────────────── 基线 ───────────────────────────────


def baselines(X, Ybin, Yreg, Yhot, split: int):
    """对照基线：输入惯性（用上一帧输入当预测）与 hotbar 多数类。"""
    prev_bin_idx = [FEATURE_KEYS.index("prev." + k) for k in BINARY]
    prev_hot_idx = FEATURE_KEYS.index("prev.hotbar")

    Xva, Xtr = X[split:], X[:split]
    Ybva, Yhva, Yrva = Ybin[split:], Yhot[split:], Yreg[split:]
    pred_bin = (Xva[:, prev_bin_idx] > 0.5).float()
    persistence_key_acc = (pred_bin == Ybva).float().mean().item()
    pred_hot = Xva[:, prev_hot_idx].round().long().clamp(0, HOTBAR_CLASSES - 1)
    persistence_hot_acc = (pred_hot == Yhva).float().mean().item()
    # 多数类（训练集）
    counts = torch.bincount(Yhot[:split], minlength=HOTBAR_CLASSES)
    majority = int(counts.argmax().item())
    majority_hot_acc = (Yhva == majority).float().mean().item()
    yaw_mae0 = Yrva[:, 0].abs().mean().item()   # 预测 0（不转）
    pitch_mae0 = Yrva[:, 1].abs().mean().item()
    return {
        "persistenceKeyAcc": round(persistence_key_acc, 5),
        "persistenceHotbarAcc": round(persistence_hot_acc, 5),
        "majorityHotbar": majority,
        "majorityHotbarAcc": round(majority_hot_acc, 5),
        "zeroYawMAE": round(yaw_mae0, 4),
        "zeroPitchMAE": round(pitch_mae0, 4),
    }


# ─────────────────────────────── 合成数据（selftest） ───────────────────────────────


def _wrap(v: float) -> float:
    v = math.fmod(v, 360.0)
    if v > 180.0:
        v -= 360.0
    if v <= -180.0:
        v += 360.0
    return v


def _clamp(v, lo, hi):
    return max(lo, min(hi, v))


def _synth_obs(st: dict) -> dict:
    return {
        "pos": [round(st["x"], 3), round(st["y"], 3), round(st["z"], 3)],
        "rotYaw": round(st["yaw"], 3),
        "rotPitch": round(st["pitch"], 3),
        "vel": [round(st["vx"], 4), round(st["vy"], 4), round(st["vz"], 4)],
        "onGround": st["on_ground"],
        "inWater": False,
        "onFire": False,
        "hp": round(st["hp"], 2),
        "maxHp": 20.0,
        "food": st["food"],
        "saturation": round(st["sat"], 2),
        "air": 300,
        "maxAir": 300,
        "inv": dict(st["inv"]),
        "blocks": {
            "below": "minecraft:stone",
            "above": "minecraft:air",
            **{
                c: {"d": round(st["block_d"][c], 2), "yaw": round(st["block_yaw"][c], 1)}
                for c in BLOCK_CATS
            },
        },
        "entities": {
            c: {
                "d": round(st["ent"][c]["d"], 2),
                "yaw": round(st["ent"][c]["yaw"], 1),
                "count": st["ent"][c]["count"],
            }
            for c in ENTITY_CATS
        },
        "dayTime": st["day"],
        "raining": st["raining"],
        "light": {"block": st["light_block"], "sky": st["light_sky"]},
    }


def _synth_input(st: dict, prev: dict | None, prev_yd: float, prev_pd: float, rng) -> dict:
    p = prev or {}

    def key(name: str, p_true: float = 0.75, keep: float = 0.9) -> bool:
        if rng.random() < keep:
            return bool(p.get(name, False))
        return rng.random() < p_true

    forward = key("forward", 0.75, 0.92)
    back = key("back", 0.08, 0.92)
    left = key("left", 0.12, 0.9)
    right = key("right", 0.12, 0.9)
    jump = key("jump", 0.15, 0.95)
    sprint = key("sprint", 0.5, 0.9)
    sneak = key("sneak", 0.2, 0.9)
    # 观测驱动的两个键：怪近 → 打；工作站近 → 用（模型可以学）
    hostile_d = st["ent"]["hostile"]["d"]
    attack = (hostile_d <= 4.0 and rng.random() < 0.9) or rng.random() < 0.015
    station_d = st["block_d"]["station"]
    use = (0 <= station_d <= 3.5 and rng.random() < 0.75) or rng.random() < 0.015

    # hotbar：夜里拿火把（3）；怪近且有石料（2）；血低且有食物（1）；
    # 白天没光且带火把（4）；其余空手（0）。规则只依赖观察，模型可学。
    night = 13000.0 <= st["day"] < 23000.0
    hot = 0
    if night and st["inv"]["torch"] > 0:
        hot = 3
    elif hostile_d < 6.0 and st["inv"]["stone"] > 0:
        hot = 2
    elif st["hp"] < 14.0 and st["inv"]["food"] > 0:
        hot = 1
    elif st["light_block"] == 0 and st["inv"]["torch"] > 0 and rng.random() < 0.35:
        hot = 4
    if rng.random() < 0.03:
        hot = rng.randrange(HOTBAR_CLASSES)
    prev_hot = int(p.get("hotbar", 0))
    hotbar_key = hot if hot != prev_hot and rng.random() < 0.9 else -1

    yaw_delta = _clamp(0.7 * prev_yd + rng.gauss(0.0, 0.9) + (rng.gauss(0, 0.4) if forward else 0.0),
                       -25.0, 25.0)
    pitch_delta = _clamp(0.6 * prev_pd + rng.gauss(0.0, 0.5), -15.0, 15.0)
    return {
        "forward": forward,
        "back": back,
        "left": left,
        "right": right,
        "jump": jump,
        "sprint": sprint,
        "sneak": sneak,
        "attack": attack,
        "use": use,
        "hotbar": hot,
        "hotbarKey": hotbar_key,
        "yawDelta": round(yaw_delta, 2),
        "pitchDelta": round(pitch_delta, 2),
        "impulseForward": 1.0 if forward else (0.0 if not back else -1.0),
        "impulseLeft": (1.0 if left else 0.0) - (1.0 if right else 0.0),
    }


def _apply_dynamics(st: dict, inp: dict, rng):
    st["yaw"] = _wrap(st["yaw"] + inp["yawDelta"])
    st["pitch"] = _clamp(st["pitch"] + inp["pitchDelta"], -89.0, 89.0)

    f = 1.0 if inp["forward"] else (-0.5 if inp["back"] else 0.0)
    s = (1.0 if inp["left"] else 0.0) - (1.0 if inp["right"] else 0.0)
    speed = 0.28 if inp["sprint"] else 0.15
    yaw_r = math.radians(st["yaw"])
    st["vx"] = round(speed * (f * -math.sin(yaw_r) + s * -math.cos(yaw_r)), 4)
    st["vz"] = round(speed * (f * math.cos(yaw_r) + s * -math.sin(yaw_r)), 4)

    if inp["jump"] and st["on_ground"]:
        st["vy"] = 0.42
        st["on_ground"] = False
    if not st["on_ground"]:
        st["vy"] -= 0.08
        st["y"] += st["vy"]
        if st["y"] <= 64.0:
            st["y"] = 64.0
            st["vy"] = 0.0
            st["on_ground"] = True
    st["x"] += st["vx"]
    st["z"] += st["vz"]

    # 缓慢变化的生存状态（hp 随机游走要零均值，否则会一路掉到 4 让 hotbar 退化）
    st["hp"] = _clamp(st["hp"] + (rng.uniform(-0.3, 0.3) if rng.random() < 0.05 else 0.0), 4.0, 20.0)
    st["food"] = int(_clamp(st["food"] + rng.choice([-1, 0, 0, 0, 1]), 4, 20))
    st["sat"] = _clamp(st["sat"] + rng.uniform(-0.2, 0.2), 0.0, 9.0)

    # 实体/方块距离随机游走
    for c in ENTITY_CATS:
        e = st["ent"][c]
        if c == "hostile":
            e["count"] = rng.choice([0, 0, 0, 1, 1, 2])
            e["d"] = 30.0 if e["count"] == 0 else _clamp(e["d"] + rng.gauss(0, 1.8), 1.2, 30.0)
        elif c == "player":
            e["count"] = 1
            e["d"] = _clamp(e["d"] + rng.gauss(0, 0.8), 1.5, 40.0)
        elif c == "animal":
            e["count"] = rng.choice([0, 1, 1, 2])
            e["d"] = 30.0 if e["count"] == 0 else _clamp(e["d"] + rng.gauss(0, 1.2), 2.0, 30.0)
        else:
            e["count"] = rng.choice([0, 0, 1])
            e["d"] = 20.0 if e["count"] == 0 else _clamp(e["d"] + rng.gauss(0, 1.0), 1.0, 20.0)
        e["yaw"] = _wrap(e["yaw"] + rng.gauss(0, 12))
    for c in BLOCK_CATS:
        if rng.random() < 0.6:
            st["block_d"][c] = _clamp(st["block_d"][c] + rng.gauss(0, 0.5), 0.8, 16.0)
        st["block_yaw"][c] = _wrap(st["block_yaw"][c] + rng.gauss(0, 6))

    st["day"] = (st["day"] + 50) % 24000
    st["raining"] = (not st["raining"]) if rng.random() < 0.002 else st["raining"]
    night = 13000.0 <= st["day"] < 23000.0
    st["light_block"] = rng.choice([0, 0, 0, 1, 3]) if night else rng.choice([0, 0, 3, 7, 7])
    st["light_sky"] = 4 if night else 15

    # 背包随机增减
    for k in ("food", "logs", "stone", "torch"):
        if rng.random() < 0.01:
            st["inv"][k] = max(0, st["inv"][k] + rng.choice([-1, 1]))
    st["inv"]["total"] = sum(st["inv"][k] for k in ("food", "logs", "stone", "torch")) + 10
    st["inv"]["empty"] = max(0, 41 - st["inv"]["total"] // 2)


def synth_records(n: int, seed: int = 7) -> list[dict]:
    """生成 raw-input schema v1 的合成记录（可控、可学习，用来跑通管线）。"""
    rng = random.Random(seed)
    st = {
        "yaw": 90.0, "pitch": 0.0, "x": 0.5, "y": 64.0, "z": 0.5,
        "vx": 0.0, "vy": 0.0, "vz": 0.0,
        "hp": 20.0, "food": 20, "sat": 5.0, "on_ground": True,
        "inv": {"total": 20, "empty": 14, "food": 5, "logs": 4, "stone": 8, "torch": 1},
        "block_d": {"log": 9.0, "planks": -1.0, "stone": 3.5, "ore": -1.0,
                    "water": -1.0, "lava": -1.0, "station": 4.5, "torch": -1.0},
        "block_yaw": {c: 0.0 for c in BLOCK_CATS},
        "ent": {
            "hostile": {"d": 20.0, "yaw": 0.0, "count": 0},
            "player": {"d": 8.0, "yaw": 0.0, "count": 1},
            "animal": {"d": 14.0, "yaw": 0.0, "count": 1},
            "item": {"d": 5.0, "yaw": 0.0, "count": 0},
        },
        "day": 6000, "raining": False, "light_block": 0, "light_sky": 15,
    }
    prev = None
    prev_yd = 0.0
    prev_pd = 0.0
    out: list[dict] = []
    for i in range(n):
        obs = _synth_obs(st)
        inp = _synth_input(st, prev, prev_yd, prev_pd, rng)
        rec = {"v": 1, "t": i * 50, "tick": i, "dim": "minecraft:overworld",
               "input": inp}
        if prev is not None:
            rec["prev"] = prev
        rec["obs"] = obs
        out.append(rec)
        prev = inp
        prev_yd = inp["yawDelta"]
        prev_pd = inp["pitchDelta"]
        _apply_dynamics(st, inp, rng)
    return out


def write_synth_jsonl(records: list[dict], out_dir: Path):
    out_dir.mkdir(parents=True, exist_ok=True)
    for old in out_dir.glob("*.jsonl"):
        old.unlink()
    f = out_dir / "input-selftest.jsonl"
    with f.open("w", encoding="utf-8", newline="\n") as fh:
        for rec in records:
            fh.write(json.dumps(rec, ensure_ascii=False))
            fh.write("\n")
    return f


# ─────────────────────────────── 主流程 ───────────────────────────────


def parse_args(argv=None):
    ap = argparse.ArgumentParser(
        description="raw-input → 底层控制 MLP 离线训练器（PyTorch，优先 Intel XPU）")
    ap.add_argument("--selftest", action="store_true",
                    help="用合成数据跑通全流程（写 JSONL → 读回 → 训练 → 导出 + 阈值断言）")
    ap.add_argument("--dir", default=".data/raw-input",
                    help="raw-input 目录（或单个 .jsonl）；默认 .data/raw-input")
    ap.add_argument("--out", default=".data/mlp/raw-model.json",
                    help="model.json 输出路径")
    ap.add_argument("--epochs", type=int, default=40)
    ap.add_argument("--hidden", type=int, default=64)
    ap.add_argument("--lr", type=float, default=1e-3)
    ap.add_argument("--batch", type=int, default=256)
    ap.add_argument("--split", type=float, default=0.8, help="时间切分：前 80%% 训练")
    ap.add_argument("--max-samples", type=int, default=200_000)
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--device", choices=["auto", "cpu", "xpu"], default="auto")
    ap.add_argument("--selftest-samples", type=int, default=6000)
    ap.add_argument("--dump-raw", default="",
                    help="selftest 合成 JSONL 落盘目录（默认 <out 目录>/selftest-raw）")
    return ap.parse_args(argv)


def main(argv=None) -> int:
    args = parse_args(argv)
    if args.epochs < 1 or args.hidden < 2 or args.batch < 1 or args.lr <= 0:
        print("[fatal] 参数不合法：epochs>=1, hidden>=2, batch>=1, lr>0", file=sys.stderr)
        return 2
    if not (0.0 < args.split < 1.0):
        print("[fatal] --split 必须在 (0,1) 内", file=sys.stderr)
        return 2

    out_path = Path(args.out)
    t_all = time.perf_counter()
    device, why = pick_device(args.device)
    ev = device_evidence(device)
    print(f"[env] torch {torch.__version__} | xpu_available={ev['xpuAvailable']} | "
          f"device={ev.get('device')} ({ev.get('deviceName')}) | {why['reason']}", flush=True)
    if ev.get("totalMemMB"):
        print(f"[env] xpu totalMem={ev['totalMemMB']} MB", flush=True)

    if args.selftest:
        dump_dir = Path(args.dump_raw) if args.dump_raw else out_path.parent / "selftest-raw"
        print(f"[data] selftest：生成 {args.selftest_samples} 条合成记录（seed={args.seed}）→ {dump_dir}")
        synth = synth_records(args.selftest_samples, seed=args.seed)
        f = write_synth_jsonl(synth, dump_dir)
        print(f"[data] 已写 {f}（{f.stat().st_size // 1024} KB），随后用真实数据路径读回")
        records, data_stats = load_records(dump_dir, args.max_samples)
        source = f"selftest:{dump_dir.as_posix()}"
    else:
        src = Path(args.dir)
        print(f"[data] 读取 raw-input：{src}")
        records, data_stats = load_records(src, args.max_samples)
        source = src.as_posix()

    if not records:
        print(f"[fatal] 没有可用记录：{args.dir}\n"
              f"        先用 --selftest 跑通管线，或用 --dir 指向 "
              f"<gameDir>/dshmc/raw-input/<world>（需要 -Ddshmc.recordInput=true 采过真人数据）",
              file=sys.stderr)
        return 1

    X, Ybin, Yreg, Yhot, bad = build_matrix(records)
    n = X.shape[0]
    if n < 16:
        print(f"[fatal] 样本太少（{n}），至少 16 条才能时间切分训练", file=sys.stderr)
        return 1
    split = max(1, min(n - 1, int(round(n * args.split))))
    print(f"[data] usable={n} bad={bad} featureDim={X.shape[1]} "
          f"train={split} val={n - split}（时间切分，前 {args.split:.0%} 训练）", flush=True)

    model, stats, t = train_model(X, Ybin, Yreg, Yhot, split, args, device)
    mtr = evaluate(model, t["Xtr"], t["Ybtr"], t["Yrtr"], t["Yhtr"], device)
    mva = evaluate(model, t["Xva"], t["Ybva"], t["Yrva"], t["Yhva"], device)
    base = baselines(X, Ybin, Yreg, Yhot, split)

    # 设备峰值显存（有 API 才记）
    try:
        if device.type == "xpu" and hasattr(torch.xpu, "max_memory_allocated"):
            ev["peakMemMB"] = int(torch.xpu.max_memory_allocated(device) / (1024 * 1024))
    except Exception:
        pass

    metrics_train = {**mtr}
    metrics_val = {**mva}
    export_model(model, stats, args, device, ev, metrics_train, metrics_val,
                 base, data_stats, source, out_path)
    total_secs = time.perf_counter() - t_all

    print(f"[metrics] train loss={mtr['loss']} keyAcc={mtr['keyAcc']:.3f} "
          f"keyF1={mtr['keyF1']:.3f} hotbarAcc={mtr['hotbarAcc']:.3f} "
          f"yawMAE={mtr['yawMAE']:.2f}° pitchMAE={mtr['pitchMAE']:.2f}°")
    print(f"[metrics] val   loss={mva['loss']} keyAcc={mva['keyAcc']:.3f} "
          f"keyF1={mva['keyF1']:.3f} hotbarAcc={mva['hotbarAcc']:.3f} "
          f"yawMAE={mva['yawMAE']:.2f}° pitchMAE={mva['pitchMAE']:.2f}°")
    print(f"[baseline] persistence keyAcc={base['persistenceKeyAcc']:.3f} "
          f"hotbarAcc={base['persistenceHotbarAcc']:.3f} "
          f"majority={base['majorityHotbar']}({base['majorityHotbarAcc']:.3f}) "
          f"zeroYawMAE={base['zeroYawMAE']:.2f}°")
    print(f"[export] {out_path}  (D={X.shape[1]} H={args.hidden} out={OUT_DIM}, "
          f"{out_path.stat().st_size // 1024} KB) · fit {stats['fitSeconds']:.2f}s · "
          f"total {total_secs:.2f}s · bestEpoch={stats['bestEpoch']}")
    print(f"[env] 训练设备：{ev.get('device')} {ev.get('deviceName')}")

    if not args.selftest:
        return 0

    # ---- selftest 断言：管线形状 + 学得动（不是“随便出个数字”） ----
    checks: list[tuple[str, bool, str]] = []

    def check(name: str, ok: bool, detail: str = ""):
        checks.append((name, bool(ok), detail))

    check("val keyAcc >= 0.80", mva["keyAcc"] >= 0.80, f"{mva['keyAcc']:.3f}")
    check("val keyAcc >= 惯性基线 - 0.02",
          mva["keyAcc"] >= base["persistenceKeyAcc"] - 0.02,
          f"{mva['keyAcc']:.3f} vs {base['persistenceKeyAcc']:.3f}")
    check("val hotbarAcc >= 0.55", mva["hotbarAcc"] >= 0.55, f"{mva['hotbarAcc']:.3f}")
    check("val hotbarAcc >= 多数类 + 0.05",
          mva["hotbarAcc"] >= base["majorityHotbarAcc"] + 0.05,
          f"{mva['hotbarAcc']:.3f} vs {base['majorityHotbarAcc']:.3f}")
    check("val yawMAE <= 1.5°", mva["yawMAE"] <= 1.5, f"{mva['yawMAE']:.2f}")
    check("val pitchMAE <= 1.0°", mva["pitchMAE"] <= 1.0, f"{mva['pitchMAE']:.2f}")
    check("训练确实在学（bestValLoss < 首轮 valLoss）",
          stats["bestValLoss"] < stats["firstValLoss"],
          f"{stats['bestValLoss']} < {stats['firstValLoss']}")

    # 模型文件能被读回、形状自洽（Java 侧按这个 schema 拼特征）
    try:
        mj = json.loads(out_path.read_text(encoding="utf-8"))
        check("model.json 可解析", isinstance(mj, dict))
        check("featureKeys 长度 == norm.min 长度",
              len(mj["featureKeys"]) == len(mj["norm"]["min"]) == X.shape[1])
        check("W1 形状 [hidden, D]",
              len(mj["W1"]) == args.hidden and len(mj["W1"][0]) == X.shape[1])
        check("W2 形状 [outDim, hidden]",
              len(mj["W2"]) == OUT_DIM and len(mj["W2"][0]) == args.hidden)
        check("b1/b2 长度", len(mj["b1"]) == args.hidden and len(mj["b2"]) == OUT_DIM)
        check("head.offsets 固定", mj["head"]["offsets"] ==
              {"binary": 0, "regression": 9, "hotbar": 11})
        check("schema == raw-input-v1", mj["schema"] == SCHEMA)
    except (OSError, KeyError, IndexError, TypeError) as e:
        check("model.json 读回/形状校验", False, repr(e))

    passed = sum(1 for _, ok, _ in checks if ok)
    print("[selftest]")
    for name, ok, detail in checks:
        print(f"  {'PASS' if ok else 'FAIL'}  {name}" + (f"  ({detail})" if detail else ""))
    print(f"[selftest] {passed}/{len(checks)} 通过 → "
          f"{'PASS' if passed == len(checks) else 'FAIL'}")
    return 0 if passed == len(checks) else 1


if __name__ == "__main__":
    sys.exit(main())
