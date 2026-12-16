package com.xrwarp.animation.camera;

import org.bukkit.Location;

/**
 * 传送动画的相机后端。实现可以是服务端真实实体（旁观相机），
 * 也可以是只存在于单个客户端里的假实体（PacketEvents 包相机）。
 *
 * <p>所有方法都在玩家实体线程调用。实现必须保证：失败时返回 false，
 * 不把异常抛给动画状态机；已经发送的客户端实体要由 {@link #stop()} 清理。</p>
 */
public interface CameraRig {

    /**
     * 在指定眼睛位置创建并接管相机。
     *
     * @param eye   相机眼睛坐标（不是脚底坐标）
     * @param yaw   水平朝向
     * @param pitch 俯仰
     * @return 是否成功接管；false 表示调用方应回退到玩家视角
     */
    boolean start(Location eye, float yaw, float pitch);

    /** 移动相机；失败返回 false，由调用方决定回退或中止。 */
    boolean move(Location eye, float yaw, float pitch);

    /** 把镜头还给玩家并清理客户端实体；重复调用必须安全。 */
    void stop();
}