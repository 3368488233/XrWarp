package com.xrwarp.animation.camera;

/**
 * 轻量 HUD 遮罩：只改客户端游戏模式，不创建实体、不接管相机。
 * 用于玩家视角动画，隐藏第一人称手、血条和快捷栏。
 */
public interface HudMask {
    /** 重复调用必须安全。 */
    void stop();
}
