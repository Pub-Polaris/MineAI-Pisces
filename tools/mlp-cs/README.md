# MlpTrain（C#/.NET 11）

基本动作 MLP 训练器。**不再使用 JS 版本**。

```powershell
# 构建
dotnet build tools\mlp-cs\MlpTrain.csproj -c Release

# 自测（合成 3 类，验证训练器）
dotnet run --project tools\mlp-cs\MlpTrain.csproj -c Release -- --selftest

# 用 MCS trace 训练
dotnet run --project tools\mlp-cs\MlpTrain.csproj -c Release -- `
  --dir P:\MCS\dshmc\trace\world --hidden 32 --epochs 120 --out .data\mlp\model.json
```

参数：`--dir/--out/--hidden/--epochs/--lr/--batch/--max-samples/--top-labels/--seed/--json`。

输出模型 JSON：`featureKeys`、`labels`、`norm{min,max}`、`W1/b1/W2/b2`、`metrics`。
训练用 `Parallel.For` 分片计算梯度（多线程）。
