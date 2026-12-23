package matrix;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;
import com.xrwarp.api.XrWarpPostTeleportEvent;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.function.Consumer;

/** 仅用于真实服务端矩阵：标记文件授权单个权限，并记录玩家实际进服/传送坐标。 */
public final class MatrixGrantPlugin extends JavaPlugin implements Listener {
    @Override
    public void onEnable() {
        try { Files.createDirectories(getDataFolder().toPath()); } catch (Exception ignored) {}
        getServer().getPluginManager().registerEvents(this, this);
        if (isFolia()) {
            try {
                Method getSched = Bukkit.class.getMethod("getGlobalRegionScheduler");
                Object scheduler = getSched.invoke(null);
                Method run = scheduler.getClass().getMethod("runAtFixedRate",
                        org.bukkit.plugin.Plugin.class, Consumer.class, long.class, long.class);
                run.invoke(scheduler, this, (Consumer<Object>) task -> poll(), 20L, 10L);
                getLogger().info("Folia global scheduler grant bridge enabled");
                return;
            } catch (Exception e) {
                getLogger().warning("Folia scheduler reflection failed: " + e);
            }
        }
        getServer().getScheduler().runTaskTimer(this, this::poll, 20L, 10L);
    }

    private boolean isFolia() {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer", false, getClass().getClassLoader());
            return true;
        } catch (Throwable ignored) {
            return getServer().getName().toLowerCase(java.util.Locale.ROOT).contains("folia");
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        record(p, p.getLocation(), "JOIN");
    }

    @EventHandler
    public void onTeleport(PlayerTeleportEvent event) {
        record(event.getPlayer(), event.getTo(), "TELEPORT:" + event.getCause());
    }

    @EventHandler
    public void onXrWarpPostTeleport(XrWarpPostTeleportEvent event) {
        if (event.getLocation() != null) record(event.getPlayer(), event.getLocation(), "XRWARP_POST");
    }

    @EventHandler
    public void onMove(PlayerMoveEvent event) {
        Location from = event.getFrom();
        Location to = event.getTo();
        if (to == null) return;
        if (Math.abs(from.getX() - to.getX()) + Math.abs(from.getY() - to.getY()) + Math.abs(from.getZ() - to.getZ()) < 1.0) return;
        record(event.getPlayer(), to, "MOVE");
    }

    private synchronized void record(Player p, Location loc, String kind) {
        if (loc == null) return;
        String line = String.format(java.util.Locale.ROOT, "POSITION %s %.2f %.2f %.2f %s%n",
                p.getName(), loc.getX(), loc.getY(), loc.getZ(), kind);
        try {
            Files.writeString(new File(getDataFolder(), "events.log").toPath(), line,
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (Exception ignored) {}
    }

    private synchronized void poll() {
        if (!isEnabled()) return;
        pollGrant();
        pollTeleport();
        pollRegion();
    }

    private void pollGrant() {
        File marker = new File(getDataFolder(), "grant.txt");
        if (!marker.isFile()) return;
        try {
            String name = Files.readString(marker.toPath(), StandardCharsets.UTF_8).trim();
            Player player = Bukkit.getPlayerExact(name);
            if (player == null) return;
            if (!player.hasPermission("xrwarp.crossserver")) {
                player.addAttachment(this, "xrwarp.crossserver", true);
                getLogger().info("granted xrwarp.crossserver to " + name);
            }
            //noinspection ResultOfMethodCallIgnored
            marker.delete();
        } catch (Exception e) {
            getLogger().warning("grant failed: " + e);
        }
    }


    /** region.txt: CREATE|world|id|minX|minY|minZ|maxX|maxY|maxZ 或 REMOVE|world|id —— 反射 WorldGuard API 管理测试区域。 */
    private void pollRegion() {
        File marker = new File(getDataFolder(), "region.txt");
        if (!marker.isFile()) return;
        try {
            String line = Files.readString(marker.toPath(), StandardCharsets.UTF_8).trim();
            //noinspection ResultOfMethodCallIgnored
            marker.delete();
            String[] parts = line.split("\\|");
            if (parts.length < 3) { getLogger().warning("bad region marker: " + line); return; }
            String action = parts[0].trim().toUpperCase(java.util.Locale.ROOT);
            String worldName = parts[1].trim();
            String id = parts[2].trim();
            org.bukkit.World world = Bukkit.getWorld(worldName);
            if (world == null) { getLogger().warning("region world missing: " + worldName); return; }
            org.bukkit.plugin.Plugin wgPlugin = Bukkit.getPluginManager().getPlugin("WorldGuard");
            if (wgPlugin == null || !wgPlugin.isEnabled()) {
                getLogger().warning("region test requires enabled WorldGuard");
                return;
            }
            ClassLoader cl = wgPlugin.getClass().getClassLoader();
            Class<?> worldGuardClass = Class.forName("com.sk89q.worldguard.WorldGuard", true, cl);
            Object worldGuard = worldGuardClass.getMethod("getInstance").invoke(null);
            Object platform = worldGuard.getClass().getMethod("getPlatform").invoke(worldGuard);
            Object container = platform.getClass().getMethod("getRegionContainer").invoke(platform);
            Class<?> weWorldClass = Class.forName("com.sk89q.worldedit.world.World", true, cl);
            Object weWorld = Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter", true, cl)
                    .getMethod("adapt", org.bukkit.World.class).invoke(null, world);
            Object manager = container.getClass().getMethod("get", weWorldClass)
                    .invoke(container, weWorld);
            if ("CREATE".equals(action)) {
                if (parts.length != 9) { getLogger().warning("bad CREATE marker: " + line); return; }
                int minX = Integer.parseInt(parts[3].trim());
                int minY = Integer.parseInt(parts[4].trim());
                int minZ = Integer.parseInt(parts[5].trim());
                int maxX = Integer.parseInt(parts[6].trim());
                int maxY = Integer.parseInt(parts[7].trim());
                int maxZ = Integer.parseInt(parts[8].trim());
                Class<?> bvClass = Class.forName("com.sk89q.worldedit.math.BlockVector3", true, cl);
                Object min = bvClass.getMethod("at", int.class, int.class, int.class)
                        .invoke(null, minX, minY, minZ);
                Object max = bvClass.getMethod("at", int.class, int.class, int.class)
                        .invoke(null, maxX, maxY, maxZ);
                Class<?> regionClass = Class.forName(
                        "com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion", true, cl);
                Object region = regionClass.getConstructor(String.class, bvClass, bvClass)
                        .newInstance(id, min, max);
                manager.getClass().getMethod("addRegion",
                        Class.forName("com.sk89q.worldguard.protection.regions.ProtectedRegion", true, cl))
                        .invoke(manager, region);
                getLogger().info("REGION_CREATED " + worldName + " " + id
                        + " " + minX + "," + minY + "," + minZ + ".." + maxX + "," + maxY + "," + maxZ);
            } else if ("REMOVE".equals(action)) {
                manager.getClass().getMethod("removeRegion", String.class).invoke(manager, id);
                getLogger().info("REGION_REMOVED " + worldName + " " + id);
            } else {
                getLogger().warning("unknown region action: " + action);
            }
        } catch (Exception e) {
            getLogger().warning("region marker failed: " + e);
        }
    }
    /** tp.txt: player|world|x|y|z —— 通过 Bukkit/Paper teleportAsync 真实跨世界传送，触发标准玩家事件。 */
    private void pollTeleport() {
        File marker = new File(getDataFolder(), "tp.txt");
        if (!marker.isFile()) return;
        try {
            String line = Files.readString(marker.toPath(), StandardCharsets.UTF_8).trim();
            //noinspection ResultOfMethodCallIgnored
            marker.delete();
            String[] parts = line.split("\\|");
            if (parts.length != 5) { getLogger().warning("bad tp marker: " + line); return; }
            String name = parts[0].trim();
            String worldName = parts[1].trim();
            double x = Double.parseDouble(parts[2].trim());
            double y = Double.parseDouble(parts[3].trim());
            double z = Double.parseDouble(parts[4].trim());
            Player player = Bukkit.getPlayerExact(name);
            org.bukkit.World world = Bukkit.getWorld(worldName);
            if (player == null || world == null) {
                getLogger().warning("tp target missing player=" + name + " world=" + worldName);
                return;
            }
            final org.bukkit.Location target = new org.bukkit.Location(world, x, y, z);
            player.getScheduler().run(this, task -> {
                getLogger().info("teleport " + name + " -> " + worldName + " " + x + "," + y + "," + z);
                player.teleportAsync(target, org.bukkit.event.player.PlayerTeleportEvent.TeleportCause.PLUGIN)
                        .whenComplete((ok, err) -> getLogger().info("teleportAsync result " + name + " ok=" + ok + " err=" + err));
            }, null);
        } catch (Exception e) {
            getLogger().warning("tp failed: " + e);
        }
    }
}
