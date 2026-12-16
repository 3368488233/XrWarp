package com.xrwarp.claim;

import com.xrwarp.model.ClaimRef;
import org.bukkit.Location;

import java.util.Optional;

/**
 * 领地 / 区域插件适配器。首次进服与随机传送查询全部 provider；
 * 任意一个返回 claim 就拒绝候选点，不存在“自己的领地可以落”的例外。
 *
 * <p>所有实现均通过反射调用，编译期不依赖任何领地插件 API；安全关键查询允许抛出异常，
 * 由 {@link ClaimRegistry} 转成 fail-closed 哨兵，绝不能把异常吞成“没有领地”。</p>
 */
public interface ClaimProvider {

    /** 插件标识，例如 lands / towny / worldguard。 */
    String id();

    /** 对应插件已安装且启用，且 API 可用。 */
    boolean available();

    /**
     * 对应插件是否已安装并启用（不要求 API 可用）。
     * 已安装但 API 不兼容时，registry 仍会把它放进查询列表，让 claimAt 抛出 fail-closed 异常，
     * 不能因为 API 探测失败就跳过领地保护。
     */
    default boolean installed() {
        return available();
    }

    /** 坐标所属 claim；无 claim 返回空。 */
    Optional<ClaimRef> claimAt(Location location);
}
