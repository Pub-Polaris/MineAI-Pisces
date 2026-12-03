using System.Collections.Concurrent;
using System.Text.Json;

namespace MlpTrain;

/// <summary>
/// MLP 训练器（C#/.NET，多线程）——用 MC trace 的 decision(feature)+result(action) 训练
/// “状态 → 基本动作”的 1 隐藏层 MLP。
///
/// 用法：
///   dotnet run --project tools/mlp-cs -- --dir P:\MCS\dshmc\trace\world --out .data/mlp/model.json
///   dotnet run --project tools/mlp-cs -- --selftest
/// </summary>
public static class Program
{
    private sealed record Sample(long T, Dictionary<string, double> Feature, string Label);

    private static string Arg(string name, string fallback)
    {
        var i = Array.IndexOf(Environment.GetCommandLineArgs(), "--" + name);
        if (i < 0) return fallback;
        var v = i + 1 < Environment.GetCommandLineArgs().Length ? Environment.GetCommandLineArgs()[i + 1] : "";
        return v.StartsWith("--") ? fallback : v;
    }

    private static int IntArg(string name, int fallback) =>
        int.TryParse(Arg(name, ""), out var v) ? v : fallback;
    private static double DoubleArg(string name, double fallback) =>
        double.TryParse(Arg(name, ""), out var v) ? v : fallback;

    public static int Main(string[] args)
    {
        if (args.Contains("--selftest")) return SelfTest();

        var dir = Arg("dir", @"P:\MCS\dshmc\trace\world");
        var outFile = Arg("out", @".data\mlp\model.json");
        var hidden = Math.Max(4, IntArg("hidden", 32));
        var epochs = Math.Max(1, IntArg("epochs", 120));
        var lr = DoubleArg("lr", 0.01);
        var batch = Math.Max(1, IntArg("batch", 64));
        var maxSamples = Math.Max(100, IntArg("max-samples", 8000));
        var topLabels = Math.Max(2, IntArg("top-labels", 10));
        var seed = IntArg("seed", 42);
        var jsonOut = args.Contains("--json");

        var files = ListJsonl(dir);
        if (files.Count == 0)
        {
            Console.Error.WriteLine("没有 .jsonl：" + dir);
            return 1;
        }

        // ---- 流式配对，只保留最近 maxSamples 条 ----
        var queue = new Queue<Sample>();
        Pending? pending = null;
        long totalRows = 0, badRows = 0;
        foreach (var f in files)
        {
            foreach (var line in File.ReadLines(f))
            {
                if (string.IsNullOrWhiteSpace(line)) continue;
                totalRows++;
                JsonDocument doc;
                try { doc = JsonDocument.Parse(line); }
                catch { badRows++; continue; }
                using (doc)
                {
                    var root = doc.RootElement;
                    if (!root.TryGetProperty("k", out var kindEl)) continue;
                    var kind = kindEl.GetString();
                    if (kind == "decision")
                    {
                        if (!root.TryGetProperty("feature", out var featEl) || featEl.ValueKind != JsonValueKind.Object)
                        {
                            pending = null;
                            continue;
                        }
                        var feat = ReadFeature(featEl);
                        var goal = root.TryGetProperty("goal", out var g) ? g.GetString() : null;
                        var action = root.TryGetProperty("action", out var a) ? a.GetString() : null;
                        var t = root.TryGetProperty("t", out var tt) && tt.TryGetInt64(out var tv) ? tv : 0;
                        if (feat.Count > 0) pending = new Pending(t, feat, goal, action);
                    }
                    else if (kind == "result" && pending != null)
                    {
                        var rGoal = root.TryGetProperty("goal", out var rg) ? rg.GetString() : null;
                        var rAction = root.TryGetProperty("action", out var ra) ? ra.GetString() : null;
                        if ((string.IsNullOrEmpty(rGoal) || string.IsNullOrEmpty(pending.Goal) || rGoal == pending.Goal)
                            && (string.IsNullOrEmpty(rAction) || string.IsNullOrEmpty(pending.Action) || rAction == pending.Action))
                        {
                            var label = string.IsNullOrEmpty(pending.Action) ? pending.Goal : pending.Action;
                            if (!string.IsNullOrEmpty(label))
                            {
                                queue.Enqueue(new Sample(pending.T, pending.Feature, label));
                                while (queue.Count > maxSamples) queue.Dequeue();
                            }
                        }
                        pending = null;
                    }
                }
            }
        }

        var samples = queue.ToList();
        if (samples.Count < 100)
        {
            Console.Error.WriteLine($"可用配对样本太少：{samples.Count}");
            return 1;
        }

        // 数值特征键（保持稳定顺序）
        var featureKeys = samples[0].Feature.Keys.OrderBy(k => k, StringComparer.Ordinal).ToList();
        var labelCounts = samples.GroupBy(s => s.Label).OrderByDescending(g => g.Count())
            .Take(topLabels).Select(g => g.Key).ToList();
        var labelIndex = labelCounts.Select((l, i) => (l, i)).ToDictionary(x => x.l, x => x.i);
        var filtered = samples.Where(s => labelIndex.ContainsKey(s.Label)).ToList();
        var xs = new double[filtered.Count][];
        var ys = new int[filtered.Count];
        for (int i = 0; i < filtered.Count; i++)
        {
            xs[i] = featureKeys.Select(k => filtered[i].Feature.TryGetValue(k, out var v) ? v : 0).ToArray();
            ys[i] = labelIndex[filtered[i].Label];
        }

        // 时间切分（已按文件/行顺序；保守按 80/20）
        var split = Math.Clamp((int)(filtered.Count * 0.8), 1, filtered.Count - 1);
        var trainX = xs.Take(split).ToArray(); var trainY = ys.Take(split).ToArray();
        var valX = xs.Skip(split).ToArray(); var valY = ys.Skip(split).ToArray();

        var D = featureKeys.Count;
        var C = labelCounts.Count;
        var min = new double[D]; var max = new double[D];
        Array.Fill(min, double.PositiveInfinity); Array.Fill(max, double.NegativeInfinity);
        foreach (var x in trainX)
            for (int j = 0; j < D; j++) { if (x[j] < min[j]) min[j] = x[j]; if (x[j] > max[j]) max[j] = x[j]; }

        var rng = new Random(seed);
        var W1 = NewMatrix(hidden, D, D, rng); var b1 = new double[hidden];
        var W2 = NewMatrix(C, hidden, hidden, rng); var b2 = new double[C];
        var order = Enumerable.Range(0, trainX.Length).ToArray();
        var sw = System.Diagnostics.Stopwatch.StartNew();
        var threads = Math.Clamp(Environment.ProcessorCount - 1, 1, 16);
        for (int ep = 0; ep < epochs; ep++)
        {
            Shuffle(order, rng);
            for (int start = 0; start < order.Length; start += batch)
            {
                var end = Math.Min(order.Length, start + batch);
                var n = end - start;
                if (n == 0) continue;
                var gW1 = new double[threads][]; var gb1 = new double[threads][];
                var gW2 = new double[threads][]; var gb2 = new double[threads][];
                for (int t = 0; t < threads; t++)
                {
                    gW1[t] = new double[hidden * D]; gb1[t] = new double[hidden];
                    gW2[t] = new double[C * hidden]; gb2[t] = new double[C];
                }
                Parallel.For(0, threads, t =>
                {
                    for (int idx = start + t; idx < end; idx += threads)
                    {
                        var oi = order[idx];
                        var x = trainX[oi];
                        var y = trainY[oi];
                        var h = new double[hidden];
                        for (int i = 0; i < hidden; i++)
                        {
                            double s = b1[i];
                            for (int j = 0; j < D; j++) s += W1[i][j] * Norm(x[j], min[j], max[j]);
                            h[i] = s > 0 ? s : 0;
                        }
                        var logits = new double[C];
                        double mx = double.NegativeInfinity;
                        for (int k = 0; k < C; k++)
                        {
                            double s = b2[k];
                            for (int i = 0; i < hidden; i++) s += W2[k][i] * h[i];
                            logits[k] = s; if (s > mx) mx = s;
                        }
                        double sum = 0;
                        var p = new double[C];
                        for (int k = 0; k < C; k++) { p[k] = Math.Exp(logits[k] - mx); sum += p[k]; }
                        for (int k = 0; k < C; k++) p[k] /= sum;
                        var dlog = new double[C];
                        for (int k = 0; k < C; k++) dlog[k] = p[k] - (k == y ? 1 : 0);
                        for (int k = 0; k < C; k++)
                        {
                            gb2[t][k] += dlog[k];
                            for (int i = 0; i < hidden; i++) gW2[t][k * hidden + i] += dlog[k] * h[i];
                        }
                        var dh = new double[hidden];
                        for (int i = 0; i < hidden; i++)
                            for (int k = 0; k < C; k++) dh[i] += W2[k][i] * dlog[k];
                        for (int i = 0; i < hidden; i++)
                        {
                            var d = h[i] > 0 ? dh[i] : 0;
                            gb1[t][i] += d;
                            for (int j = 0; j < D; j++) gW1[t][i * D + j] += d * Norm(x[j], min[j], max[j]);
                        }
                    }
                });
                var scale = lr / n;
                for (int t = 0; t < threads; t++)
                {
                    for (int i = 0; i < hidden; i++)
                    {
                        b1[i] -= scale * gb1[t][i];
                        for (int j = 0; j < D; j++) W1[i][j] -= scale * gW1[t][i * D + j];
                    }
                    for (int k = 0; k < C; k++)
                    {
                        b2[k] -= scale * gb2[t][k];
                        for (int i = 0; i < hidden; i++) W2[k][i] -= scale * gW2[t][k * hidden + i];
                    }
                }
            }
        }

        static double[] Row(int i, int j, int fanIn, Random r)
        {
            var row = new double[j];
            var s = Math.Sqrt(2.0 / fanIn);
            for (int k = 0; k < j; k++) row[k] = (r.NextDouble() * 2 - 1) * s;
            return row;
        }
        static double[][] NewMatrix(int rows, int cols, int fanIn, Random r)
        {
            var m = new double[rows][];
            for (int i = 0; i < rows; i++) m[i] = Row(i, cols, fanIn, r);
            return m;
        }
        static void Shuffle(int[] a, Random r)
        {
            for (int i = a.Length - 1; i > 0; i--)
            {
                var j = r.Next(i + 1);
                (a[i], a[j]) = (a[j], a[i]);
            }
        }
        static double Norm(double v, double lo, double hi)
        {
            var span = hi - lo;
            return span > 1e-9 ? (v - lo) / span : 0;
        }

        var trainMetric = Evaluate(trainX, trainY, W1, b1, W2, b2, min, max, hidden, C, D);
        var valMetric = Evaluate(valX, valY, W1, b1, W2, b2, min, max, hidden, C, D);
        var majority = MajorityBaseline(trainY, valY);
        sw.Stop();

        var model = new
        {
            v = 1,
            createdAt = DateTime.UtcNow.ToString("O"),
            featureKeys,
            labels = labelCounts,
            hidden,
            norm = new { min, max },
            W1, b1, W2, b2,
            metrics = new
            {
                samples = filtered.Count,
                train = trainMetric,
                val = valMetric,
                majorityBaseline = majority,
                epochs,
                lr,
                hidden,
                rows = totalRows,
                badRows,
                trainSeconds = Math.Round(sw.Elapsed.TotalSeconds, 2),
            }
        };

        Directory.CreateDirectory(Path.GetDirectoryName(Path.GetFullPath(outFile))!);
        File.WriteAllText(outFile, JsonSerializer.Serialize(model));
        if (jsonOut)
        {
            Console.WriteLine(JsonSerializer.Serialize(model.metrics, new JsonSerializerOptions { WriteIndented = true }));
        }
        else
        {
            Console.WriteLine($"MLP D={D} H={hidden} C={C} · samples={filtered.Count}（train {trainX.Length}/val {valX.Length}）");
            Console.WriteLine($"  train acc={trainMetric.acc:P1} macroF1={trainMetric.macroF1:P1}");
            Console.WriteLine($"  val   acc={valMetric.acc:P1} macroF1={valMetric.macroF1:P1} · 多数类基线={majority:P1}");
            Console.WriteLine($"  actions={string.Join(",", labelCounts)} · {sw.Elapsed.TotalSeconds:F1}s · model → {outFile}");
        }
        return 0;
    }

    private sealed record Pending(long T, Dictionary<string, double> Feature, string? Goal, string? Action);

    private static List<string> ListJsonl(string dir)
    {
        var list = new List<string>();
        if (!Directory.Exists(dir)) return list;
        foreach (var f in Directory.GetFiles(dir, "*.jsonl", SearchOption.AllDirectories).OrderBy(x => x, StringComparer.Ordinal))
            list.Add(f);
        return list;
    }

    private static Dictionary<string, double> ReadFeature(JsonElement el)
    {
        var d = new Dictionary<string, double>(StringComparer.Ordinal);
        foreach (var p in el.EnumerateObject())
        {
            switch (p.Value.ValueKind)
            {
                case JsonValueKind.Number when p.Value.TryGetDouble(out var v): d[p.Name] = v; break;
                case JsonValueKind.True: d[p.Name] = 1; break;
                case JsonValueKind.False: d[p.Name] = 0; break;
            }
        }
        return d;
    }

    private static Metric Evaluate(double[][] x, int[] y, double[][] W1, double[] b1,
        double[][] W2, double[] b2, double[] min, double[] max, int hidden, int C, int D)
    {
        var ok = 0;
        var tp = new int[C]; var fp = new int[C]; var fn = new int[C];
        for (int n = 0; n < x.Length; n++)
        {
            var h = new double[hidden];
            for (int i = 0; i < hidden; i++)
            {
                double s = b1[i];
                for (int j = 0; j < D; j++) s += W1[i][j] * Norm(x[n][j], min[j], max[j]);
                h[i] = s > 0 ? s : 0;
            }
            var best = 0; var bestV = double.NegativeInfinity;
            for (int k = 0; k < C; k++)
            {
                double s = b2[k];
                for (int i = 0; i < hidden; i++) s += W2[k][i] * h[i];
                if (s > bestV) { bestV = s; best = k; }
            }
            if (best == y[n]) { ok++; tp[y[n]]++; }
            else { fp[best]++; fn[y[n]]++; }
        }
        double macro = 0; var used = 0;
        for (int k = 0; k < C; k++)
        {
            if (tp[k] + fn[k] == 0) continue;
            var prec = tp[k] + fp[k] == 0 ? 0 : (double)tp[k] / (tp[k] + fp[k]);
            var rec = (double)tp[k] / (tp[k] + fn[k]);
            macro += prec + rec == 0 ? 0 : 2 * prec * rec / (prec + rec);
            used++;
        }
        return new Metric(x.Length, (double)ok / Math.Max(1, x.Length), used == 0 ? 0 : macro / used);

        static double Norm(double v, double lo, double hi)
        {
            var span = hi - lo;
            return span > 1e-9 ? (v - lo) / span : 0;
        }
    }

    private sealed record Metric(int n, double acc, double macroF1);

    private static double MajorityBaseline(int[] trainY, int[] valY)
    {
        var top = trainY.GroupBy(x => x).OrderByDescending(g => g.Count()).First().Key;
        return valY.Length == 0 ? 0 : (double)valY.Count(y => y == top) / valY.Length;
    }

    private static int SelfTest()
    {
        // 合成 3 类，验证训练器能学到（不依赖 MC 数据）
        var rng = new Random(1);
        var xs = new List<double[]>(); var ys = new List<int>();
        for (int i = 0; i < 900; i++)
        {
            var c = i % 3;
            var x = new double[8];
            for (int j = 0; j < 8; j++) x[j] = rng.NextDouble();
            x[c] += 2.0;
            xs.Add(x); ys.Add(c);
        }
        var model = TrainForTest(xs.Take(600).ToArray(), ys.Take(600).ToArray(), 8, 3, 16, 80, 0.05);
        var m = Evaluate(xs.Skip(600).ToArray(), ys.Skip(600).ToArray(), model.W1, model.b1, model.W2, model.b2,
            Enumerable.Repeat(0.0, 8).ToArray(), Enumerable.Repeat(3.0, 8).ToArray(), 16, 3, 8);
        Console.WriteLine($"selftest acc={m.acc:P1} macroF1={m.macroF1:P1}");
        return m.acc > 0.85 ? 0 : 1;
    }

    private static (double[][] W1, double[] b1, double[][] W2, double[] b2) TrainForTest(
        double[][] x, int[] y, int D, int C, int H, int epochs, double lr)
    {
        var rng = new Random(2);
        var W1 = new double[H][]; for (int i = 0; i < H; i++) W1[i] = Enumerable.Range(0, D).Select(_ => (rng.NextDouble() * 2 - 1) * 0.5).ToArray();
        var b1 = new double[H];
        var W2 = new double[C][]; for (int k = 0; k < C; k++) W2[k] = Enumerable.Range(0, H).Select(_ => (rng.NextDouble() * 2 - 1) * 0.5).ToArray();
        var b2 = new double[C];
        for (int ep = 0; ep < epochs; ep++)
        {
            for (int n = 0; n < x.Length; n++)
            {
                var h = new double[H];
                for (int i = 0; i < H; i++) { double s = b1[i]; for (int j = 0; j < D; j++) s += W1[i][j] * x[n][j]; h[i] = Math.Max(0, s); }
                var logits = new double[C];
                for (int k = 0; k < C; k++) { double s = b2[k]; for (int i = 0; i < H; i++) s += W2[k][i] * h[i]; logits[k] = s; }
                var mx = logits.Max(); var p = logits.Select(v => Math.Exp(v - mx)).ToArray(); var sum = p.Sum();
                for (int k = 0; k < C; k++) p[k] /= sum;
                for (int k = 0; k < C; k++) p[k] -= k == y[n] ? 1 : 0;
                for (int k = 0; k < C; k++)
                {
                    b2[k] -= lr * p[k];
                    for (int i = 0; i < H; i++) W2[k][i] -= lr * p[k] * h[i];
                }
                var dh = new double[H];
                for (int i = 0; i < H; i++) for (int k = 0; k < C; k++) dh[i] += W2[k][i] * p[k];
                for (int i = 0; i < H; i++)
                {
                    var d = h[i] > 0 ? dh[i] : 0;
                    b1[i] -= lr * d;
                    for (int j = 0; j < D; j++) W1[i][j] -= lr * d * x[n][j];
                }
            }
        }
        return (W1, b1, W2, b2);
    }
}
