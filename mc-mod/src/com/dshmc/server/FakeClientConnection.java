package com.dshmc.server;

import com.dshmc.bridge.Log;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.network.Connection;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;

import javax.annotation.Nullable;
import java.lang.reflect.Field;

/**
 * 假玩家的"网络连接"。
 *
 * 假玩家不是真的客户端，但服务端所有玩家逻辑都假设 `player.connection != null` 且
 * 底层有个 netty channel。这里就是那根假管子：
 *   · `send()` 全部丢弃 —— 反正没人收
 *   · `handleDisconnection()` 空 —— 不能因为"没连上"就把玩家踢了
 *   · `setReadOnly()` 空 —— 否则会被标记成只读、再也不发包
 *
 * 🔴 channel 字段是 private。Curtain 用 mixin 接口设它；我们纯 javac 构建没有 mixin，
 *    所以用反射。反射失败**不致命**（只记一条日志继续）—— 大部分路径只走 `send()`，
 *    我们已经覆盖了。真出 NPE 会带 "channel" 字样，能立刻定位。
 *
 * 参考：Gu-ZT/Curtain 的 FakeClientConnection（NeoForge 1.21）
 */
public class FakeClientConnection extends Connection {

    public FakeClientConnection(PacketFlow flow) {
        super(flow);
        attachChannel(this);
    }

    /** 反射塞一个 EmbeddedChannel，让 `connection.channel()` 不为 null */
    private static void attachChannel(Connection conn) {
        try {
            Field f = Connection.class.getDeclaredField("channel");
            f.setAccessible(true);
            f.set(conn, new EmbeddedChannel());
        } catch (Throwable t) {
            // 模块系统可能不让改；记录但不中断
            Log.warn("假连接无法设置 channel（" + t.getClass().getSimpleName() + ": " + t.getMessage()
                    + "）—— 若出现 NPE 请加 --add-opens 或改用 mixin");
        }
    }

    @Override
    public void setReadOnly() {
        // 故意不做事：假玩家要能继续"发包"
    }

    @Override
    public void send(Packet<?> packet, @Nullable PacketSendListener listener) {
        // 丢弃。假玩家没有对端。
    }

    @Override
    public void handleDisconnection() {
        // 故意不做事：不能因为"连接断开"就把假玩家踢下线
    }
}
