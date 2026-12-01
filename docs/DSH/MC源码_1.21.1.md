# 反编译 1.21.1：按代码说话

> 2026-12-02。用户要求：不要只靠"MC 常识"，要能反编译至少 1.21.1 的 jar 来核对。
> 本机没有 Gradle 开发环境，但已装 NeoForge，可直接反编译本地 jar。

## 1. 工具与 jar 来源

| 项 | 值 |
|---|---|
| 反编译器 | [Vineflower 1.11.1](https://repo1.maven.org/maven2/org/vineflower/vineflower/1.11.1/)（`.data/vineflower-1.11.1.jar`，不入库） |
| 主 jar（NeoForge 补丁版，Mojang 映射） | `F:\SAK\.minecraft\libraries\net\neoforged\neoforge\21.1.267\neoforge-21.1.267-client.jar` |
| 完整官方映射 jar（补 NeoForge 没改的类） | `F:\SAK\.minecraft\libraries\net\minecraft\client\1.21.1\client-1.21.1-official.jar` |
| 版本 jar | `F:\SAK\.minecraft\versions\1.21.1-NeoForge_21.1.267\1.21.1-NeoForge_21.1.267.jar` |
| 输出 | `.data/mc-src/1.21.1/`（gitignored） |

```bash
node tools/decompile-mc.mjs                       # 默认类：Level/ServerLevel/Player/Inventory/Creeper/SwellGoal
node tools/decompile-mc.mjs --classes net/minecraft/world/entity/monster/Skeleton
node tools/decompile-mc.mjs --force               # 清空重来
```

实现要点：两个大 jar 的 `jar tf` 清单超过 spawnSync 默认 1MB buffer，必须加 `maxBuffer`（否则会误报"所有 jar 里都没有"）。

## 2. 核对结果（代码 vs 我之前的"常识"）

### 2.1 苦力怕：退 2 格没用，必须 >7 格或断视线

`SwellGoal.java`：

```java
canUse: creeper.getSwellDir() > 0 || target != null && distanceToSqr(target) < 9.0
tick:
  if (target == null)                    setSwellDir(-1)
  else if (distanceToSqr(target) > 49.0) setSwellDir(-1)
  else if (!hasLineOfSight(target))      setSwellDir(-1)
  else                                   setSwellDir(1)
```

`Creeper.java`：每 tick `swell += swellDir`，`swell<0` 归零，`swell >= maxSwell(30)` 爆炸。

结论：
- 3 格内开始膨胀（`<9.0` 平方距离）；
- 膨胀开始后，只有 **>7 格（49 平方）** 或 **失去视线** 才会降温（每 tick -1）；
- 所以"后退 2 格"完全不会让膨胀下降，反而可能停在 5~7 格继续被吹；
- 正确做法：撤到 >7 格（我们留到 10 格），或打断视线，或快速击杀。

实现：`Combat.creeperDanger(swellDir, distSqr) = distSqr <= 64 || (swellDir > 0 && distSqr <= 100)`；
ATTACK 遇到苦力怕先按这个判据撤，FLEE 的成功阈值仍是 10 格。自检 `creeper-fuse`。

### 2.2 `Level.isNight()` 为什么在测试里为 false

`Level.java`：

```java
public boolean isDay() {
  return !this.dimensionType().hasFixedTime() && this.skyDarken < 4;
}
public boolean isNight() {
  return !this.dimensionType().hasFixedTime() && !this.isDay();
}
```

- `skyDarken` 是缓存的天空暗度字段，由 `updateSkyBrightness()` 在 tick 里更新，**不是**现算 dayTime；
- 我们在自检里 `setDayTime(18000)` 后**同一 tick** 调 `isNight()`，`skyDarken` 还是白天的值 → 返回 false；
- 所以之前记的"flat 世界 isNight 恒 false"是**错误归因**：根因是缓存更新时机。
- 另外 `hasFixedTime()` 为 true 的维度（下界/末地）`isDay/isNight` 恒为 false。

维护判断继续直接用 dayTime（13000–23000 判夜），不要依赖 `isNight()`。

### 2.3 攻击冷却/横扫（`Player.attack`）

```java
float f2 = this.getAttackStrengthScale(0.5F);
... 暴击/横扫条件里用到 f2、onGround()、getSpeed()、ItemAbilities.SWORD_SWEEP ...
this.resetAttackStrengthTicker();   // 攻击后清零
```

- 冷却进度影响伤害、击退、暴击/横扫判定；
- 剑的横扫要求在地面、速度低、未暴击、且物品支持 `SWORD_SWEEP`；
- 这解释了为什么"每 500ms 空挥"很亏：`getAttackStrengthScale` 只有 ~0.2 时伤害被大幅缩放。

### 2.4 背包槽位（`Inventory`）

```java
public static final int SLOT_OFFHAND = 40;
public static final int[] ALL_ARMOR_SLOTS = new int[]{0, 1, 2, 3};
items  = withSize(36);
armor  = withSize(4);
offhand = 1;
compartments = [items, armor, offhand];
```

`getContainerSize()` = 41，`getItem(i)` 跨 compartments。所以：
- 主背包是 0–35，装备在 36–39（相对 armor 的 0–3），副手 40；
- 扫全容器会把"已穿上的甲"当成背包物品再穿一次（`equipArmor` 已限制 0–35）。

## 3. 继续反编译的建议

- 新增要看的行为：`Skeleton`/`Zombie`/`Phantom` 的 AI goal、`LivingEntity.hurt` 的伤害结算、`BlockBehaviour` 的放置条件；
- 反编译整个包会产生很多文件，按类名 `--classes` 挑着看即可；
- 代码是 Mojang 官方映射名，和我们的 mod 代码直接对得上。
