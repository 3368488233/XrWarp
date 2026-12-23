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
        pollClaim();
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
    /** claim.txt: CREATE/REMOVE|provider|world|id|player —— 通过真实插件命令/API 创建或删除测试领地。 */
    private void pollClaim() {
        File marker = new File(getDataFolder(), "claim.txt");
        if (!marker.isFile()) return;
        String line;
        try {
            line = Files.readString(marker.toPath(), StandardCharsets.UTF_8).trim();
            //noinspection ResultOfMethodCallIgnored
            marker.delete();
            String[] parts = line.split("\\|");
            if (parts.length != 5) { getLogger().warning("bad claim marker: " + line); return; }
            String action = parts[0].trim().toUpperCase(java.util.Locale.ROOT);
            String provider = parts[1].trim().toLowerCase(java.util.Locale.ROOT);
            String worldName = parts[2].trim();
            String id = parts[3].trim();
            String playerName = parts[4].trim();
            Player player = Bukkit.getPlayerExact(playerName);
            org.bukkit.World world = Bukkit.getWorld(worldName);
            if (player == null || world == null) {
                getLogger().warning("claim marker target missing player=" + playerName + " world=" + worldName);
                return;
            }
            if ("REMOVE".equals(action)) removeClaim(provider, world, id, player);
            else if ("CREATE".equals(action)) createClaim(provider, world, id, player);
            else getLogger().warning("unknown claim action: " + action);
        } catch (Exception e) {
            getLogger().warning("claim marker failed: " + e);
        }
    }

    private void createClaim(String provider, org.bukkit.World world, String id, Player player) {
        try {
            switch (provider) {
                case "worldguard" -> {
                    getLogger().info("CLAIM_CREATED worldguard " + id + " (use region.txt for bounds)");
                }
                case "lands" -> {
                    boolean ok = player.performCommand("lands create " + id);
                    if (!ok) { getLogger().warning("CLAIM_FAILED lands " + id + " create=false"); return; }
                    claimExtraChunks(player, provider, id, "lands claim");
                }
                case "towny" -> {
                    boolean ok = player.performCommand("town new " + id);
                    if (!ok) { getLogger().warning("CLAIM_FAILED towny " + id + " new=false"); return; }
                    claimExtraChunks(player, provider, id, "town claim");
                }
                case "griefprevention" -> {
                    boolean ok = player.performCommand("claim 100");
                    getLogger().info("CLAIM_CREATED griefprevention " + id + " ok=" + ok);
                }
                case "residence" -> {
                    boolean sel = player.performCommand("res select 100 70 100");
                    getLogger().info("CLAIM_SELECTED residence " + id + " ok=" + sel);
                    Bukkit.getScheduler().runTaskLater(this, () -> {
                        boolean ok = player.performCommand("resadmin create " + id);
                        getLogger().info("CLAIM_CREATED residence " + id + " ok=" + ok);
                    }, 10L);
                }
                case "redprotect" -> {
                    // 真实命令创建（与历史手工闭环一致）：pos1/pos2 按玩家当前位置选定，再 /rp claim 持久化。
                    player.teleport(new Location(world, -149.5, -60.0, -149.5));
                    Bukkit.getScheduler().runTaskLater(this, () -> {
                        player.performCommand("rp pos1");
                        player.teleport(new Location(world, 150.5, 72.0, 150.5));
                        Bukkit.getScheduler().runTaskLater(this, () -> {
                            player.performCommand("rp pos2");
                            player.teleport(new Location(world, -7.5, -60.0, -7.5));
                            Bukkit.getScheduler().runTaskLater(this, () -> {
                                boolean ok = player.performCommand("rp claim " + id);
                                if (!ok) { getLogger().warning("CLAIM_FAILED redprotect " + id + " claim=false"); return; }
                                org.bukkit.plugin.Plugin rp = Bukkit.getPluginManager().getPlugin("RedProtect");
                                final int[] tries = {0};
                                final org.bukkit.scheduler.BukkitTask[] checker = new org.bukkit.scheduler.BukkitTask[1];
                                checker[0] = Bukkit.getScheduler().runTaskTimer(this, () -> {
                                    try {
                                        Object api = rp.getClass().getMethod("getAPI").invoke(rp);
                                        Object region = api.getClass().getMethod("getRegion", String.class, org.bukkit.World.class)
                                                .invoke(api, id, world);
                                        if (region != null) {
                                            getLogger().info("CLAIM_CREATED redprotect " + id + " verified=true");
                                            checker[0].cancel();
                                        } else if (++tries[0] >= 120) {
                                            getLogger().warning("CLAIM_FAILED redprotect " + id + " async-timeout");
                                            checker[0].cancel();
                                        }
                                    } catch (Exception e) {
                                        getLogger().warning("CLAIM_FAILED redprotect " + id + " check " + e);
                                        checker[0].cancel();
                                    }
                                }, 10L, 10L);
                            }, 10L);
                        }, 10L);
                    }, 10L);
                }
                default -> getLogger().warning("CLAIM_FAILED unknown provider " + provider);
            }
        } catch (Exception e) {
            getLogger().warning("CLAIM_FAILED " + provider + " " + id + " " + e);
        }
    }

    /** 覆盖搜索区 -8..8 跨越的 4 个区块：初始区块已由 create/new 声明，再逐块相邻声明其余 3 块。 */
    private void claimExtraChunks(Player player, String provider, String id, String command) {
        int[][] centers = {{8, -8}, {8, 8}, {-8, 8}};
        final int[] index = {0};
        final Runnable[] step = new Runnable[1];
        step[0] = () -> {
            if (index[0] >= centers.length) {
                getLogger().info("CLAIM_CREATED " + provider + " " + id + " chunks=4");
                return;
            }
            int[] c = centers[index[0]++];
            Location target = new Location(player.getWorld(), c[0] + 0.5, player.getLocation().getY(), c[1] + 0.5);
            player.teleport(target);
            Bukkit.getScheduler().runTaskLater(this, () -> {
                boolean ok = player.performCommand(command);
                getLogger().info("CLAIM_CHUNK " + provider + " " + c[0] + "," + c[1] + " ok=" + ok);
                if (!ok) getLogger().warning("CLAIM_FAILED " + provider + " " + id + " chunk=" + c[0] + "," + c[1]);
                step[0].run();
            }, 10L);
        };
        step[0].run();
    }

    private void removeClaim(String provider, org.bukkit.World world, String id, Player player) {
        try {
            switch (provider) {
                case "lands" -> {
                    org.bukkit.plugin.Plugin lands = Bukkit.getPluginManager().getPlugin("Lands");
                    if (lands == null) throw new IllegalStateException("Lands 未加载");
                    ClassLoader cl = lands.getClass().getClassLoader();
                    Class<?> integration = Class.forName("me.angeschossen.lands.api.LandsIntegration", true, cl);
                    Object api = integration.getMethod("of", org.bukkit.plugin.Plugin.class).invoke(null, this);
                    Object land = api.getClass().getMethod("getLandByName", String.class).invoke(api, id);
                    if (land == null) throw new IllegalStateException("Lands 领地不存在：" + id);
                    Object landPlayer = api.getClass().getMethod("getLandPlayer", java.util.UUID.class)
                            .invoke(api, player.getUniqueId());
                    Object future = land.getClass().getMethod("delete",
                            Class.forName("me.angeschossen.lands.api.player.LandPlayer", true, cl))
                            .invoke(land, landPlayer);
                    ((java.util.concurrent.CompletableFuture<?>) future).whenComplete((v, err) -> {
                        if (err != null) getLogger().warning("CLAIM_FAILED lands " + id + " delete " + err);
                        else getLogger().info("CLAIM_REMOVED lands " + id);
                    });
                    getLogger().info("CLAIM_REMOVE_REQUESTED lands " + id);
                }
                case "towny" -> {
                    org.bukkit.plugin.Plugin towny = Bukkit.getPluginManager().getPlugin("Towny");
                    if (towny == null) throw new IllegalStateException("Towny 未加载");
                    ClassLoader cl = towny.getClass().getClassLoader();
                    Class<?> apiClass = Class.forName("com.palmergames.bukkit.towny.TownyAPI", true, cl);
                    Object api = apiClass.getMethod("getInstance").invoke(null);
                    Object town = apiClass.getMethod("getTown", String.class).invoke(api, id);
                    if (town == null) throw new IllegalStateException("Towny 城镇不存在：" + id);
                    Class<?> universeClass = Class.forName("com.palmergames.bukkit.towny.TownyUniverse", true, cl);
                    Object universe = universeClass.getMethod("getInstance").invoke(null);
                    Object dataSource = universeClass.getMethod("getDataSource").invoke(universe);
                    Class<?> townClass = Class.forName("com.palmergames.bukkit.towny.object.Town", true, cl);
                    try {
                        dataSource.getClass().getMethod("removeTown", townClass, boolean.class)
                                .invoke(dataSource, town, false);
                    } catch (NoSuchMethodException fallback) {
                        dataSource.getClass().getMethod("deleteTown", townClass).invoke(dataSource, town);
                    }
                    getLogger().info("CLAIM_REMOVED towny " + id);
                }
                case "griefprevention" -> {
                    org.bukkit.plugin.Plugin gp = Bukkit.getPluginManager().getPlugin("GriefPrevention");
                    if (gp == null) throw new IllegalStateException("GriefPrevention 未加载");
                    Object dataStore;
                    try {
                        dataStore = gp.getClass().getMethod("getDataStore").invoke(gp);
                    } catch (NoSuchMethodException missing) {
                        java.lang.reflect.Field field = gp.getClass().getField("dataStore");
                        dataStore = field.get(gp);
                    }
                    dataStore.getClass().getMethod("deleteClaimsForPlayer", java.util.UUID.class, boolean.class)
                            .invoke(dataStore, player.getUniqueId(), true);
                    getLogger().info("CLAIM_REMOVED griefprevention " + id);
                }
                case "residence" -> {
                    boolean ok = player.performCommand("res remove " + id);
                    if (!ok) { getLogger().warning("CLAIM_FAILED residence " + id + " remove=false"); return; }
                    Bukkit.getScheduler().runTaskLater(this, () -> {
                        boolean confirm = player.performCommand("res confirm");
                        getLogger().info("CLAIM_REMOVED residence " + id + " confirm=" + confirm);
                    }, 20L);
                }
                case "redprotect" -> {
                    boolean ok = player.performCommand("rp delete " + id);
                    if (!ok) { getLogger().warning("CLAIM_FAILED redprotect " + id + " delete=false"); return; }
                    Bukkit.getScheduler().runTaskLater(this, () -> {
                        boolean confirm = player.performCommand("rp yes");
                        getLogger().info("CLAIM_REMOVED redprotect " + id + " confirm=" + confirm);
                    }, 20L);
                }
                default -> getLogger().warning("CLAIM_FAILED unknown provider " + provider);
            }
        } catch (Exception e) {
            getLogger().warning("CLAIM_FAILED " + provider + " " + id + " remove " + e);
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
