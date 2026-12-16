package com.xrwarp.random;

/**
 * 点池与宿主之间的最小契约。抽成接口是为了让点池的队列 / 等待者逻辑
 * 可以脱离 Bukkit 做纯 Java 单测，管理器只负责真正的世界与调度。
 */
public interface PoolHost {

    /** 提交一次候选点生成；实现方必须保证最终调用 finishAttempt。 */
    void generate(SpotPool pool);

    /** 落点保鲜期（毫秒）。 */
    long spotTtlMillis();

}
