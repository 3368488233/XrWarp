package com.xrwarp.model;

/**
 * 某个坐标被某个领地插件 claim 的引用。
 *
 * <p>随机传送只关心“这里有没有领地”，不关心领地属于谁，因此不保存 owner/member 信息。
 * 这样也避免了“新玩家已被预加入某领地”时出现“自己的领地可以落”的例外。</p>
 */
public record ClaimRef(String providerId, String claimId) {
}
