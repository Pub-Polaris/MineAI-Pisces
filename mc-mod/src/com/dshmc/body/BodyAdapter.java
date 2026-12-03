package com.dshmc.body;

import java.util.List;

/**
 * 身体适配器：把"决策脑"和"身体实现"解耦（Body Contract 的服务端侧接口）。
 *
 * 实现方只需回答三件事：我叫什么、我会什么、我看见什么 / 我做什么。
 * 目前有两个实现：
 *   · {@code ServerFakeBody} —— 单 Sakura（包装现有 {@code FakePlayer} + {@code ServerActions}）
 *   · {@code com.dshmc.swarm.SwarmAgentBody} —— 蜂群里的一个小人（底层控制）
 *
 * 约定：
 *   · {@link #observe()} 可能返回 null（身体不在场/已死透），调用方要处理；
 *   · {@link #act(BodyContract.Action)} 必须返回回执，不允许抛异常（实现方自己兜）。
 */
public interface BodyAdapter {

    /** 身体标识，例如 {@code server-fake:Sakura}。 */
    String bodyName();

    /** 支持的能力（见 {@link BodyContract#ACTION_CAPABILITY} 的值）。 */
    List<String> capabilities();

    /** 读一份观察；身体不在场返回 null。 */
    BodyContract.Observation observe();

    /** 执行一个动作；失败也返回回执（ok=false + error）。 */
    BodyContract.ActionResult act(BodyContract.Action action);

    /** 该动作在能力表里且本实现声称会做。 */
    default boolean supports(String action) {
        return BodyContract.supports(capabilities(), action);
    }
}
