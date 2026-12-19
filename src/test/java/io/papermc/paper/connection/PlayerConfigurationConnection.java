package io.papermc.paper.connection;

import com.destroystokyo.paper.profile.PlayerProfile;

/** 测试桩：模拟 Paper 26.x 配置阶段连接，仅暴露首次进服逻辑读取的 profile。 */
public interface PlayerConfigurationConnection {
    PlayerProfile getProfile();
}
