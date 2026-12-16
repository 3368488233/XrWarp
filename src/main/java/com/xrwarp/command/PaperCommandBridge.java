package com.xrwarp.command;

import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.Collection;
import java.util.List;

/**
 * Paper 新版 Brigadier 命令注册桥。
 *
 * <p>Paper 26.4 起，{@code plugin.yml} 里的传统 Bukkit 命令会被序列化成
 * {@code string()} 参数；新版 {@code ClientboundCommandsPacket} 不再接受这种参数，
 * 玩家客户端会完全看不到插件命令（控制台/Rcon 仍能执行）。这里用 Paper 的
 * {@link Commands#register(String, String, Collection, BasicCommand)} 注册无参数节点的
 * 命令，由 {@link BasicCommand} 自己解析原始参数，既兼容 26.4，也不影响旧版 Paper/Spigot。</p>
 *
 * <p>本类只在服务端版本为 26.x 时由主类加载；旧版服务端不会触碰 Paper 生命周期 API。</p>
 */
public final class PaperCommandBridge {

    private PaperCommandBridge() {
    }

    /**
     * 注册玩家命令和管理命令。必须在插件启用阶段调用；Paper 会把它并入服务端命令树。
     *
     * @param plugin 主插件，提供 lifecycle manager
     * @param player 玩家命令执行器
     * @param admin  管理命令执行器
     */
    public static void register(JavaPlugin plugin, XrWarpCommand player, AdminCommand admin) {
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            Commands commands = event.registrar();
            commands.register("xrwarp", "随机传送到安全落点", List.of("xw"), new BasicCommand() {
                @Override
                public void execute(CommandSourceStack source, String[] args) {
                    player.run(source.getSender(), args);
                }

                @Override
                public Collection<String> suggest(CommandSourceStack source, String[] args) {
                    return player.complete(source.getSender(), args);
                }
            });
            commands.register("xrwarpadmin", "XrWarp 管理命令", List.of(), new BasicCommand() {
                @Override
                public void execute(CommandSourceStack source, String[] args) {
                    admin.run(source.getSender(), args);
                }

                @Override
                public Collection<String> suggest(CommandSourceStack source, String[] args) {
                    return admin.complete(source.getSender(), args);
                }
            });
        });
    }
}
