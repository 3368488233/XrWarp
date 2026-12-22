package com.xrwarp;

import com.xrwarp.animation.AnimationRecovery;
import com.xrwarp.module.FirstJoinService;
import com.xrwarp.module.PaidRtpJournal;

import java.util.logging.Logger;

/**
 * 启动 IO 阶段产出的不可变装配结果。
 *
 * <p>动画恢复表、收费 RTP WAL、CMI 冲突探测与经济未决记录恢复都在 {@code XrWarp-IO}
 * 线程完成；主线程只接收本对象并完成内存接线，不读盘、不调用 Vault 经济接口。</p>
 */
public record StartupIoPreparation(AnimationRecovery animationRecovery,
                                   PaidRtpJournal paidJournal,
                                   FirstJoinService.CmiConflict cmiConflict) {

    /** 启动取消/失败时在 IO 线程安全释放已打开的启动资源。 */
    public void closeQuietly(Logger logger) {
        if (animationRecovery != null) {
            try {
                animationRecovery.shutdown();
                animationRecovery.flushBlocking();
            } catch (Throwable failure) {
                if (logger != null) {
                    logger.fine("关闭启动动画恢复表失败：" + failure.getMessage());
                }
            }
        }
        if (paidJournal != null) {
            try {
                paidJournal.close();
            } catch (Throwable failure) {
                if (logger != null) {
                    logger.fine("关闭启动收费 RTP 日志失败：" + failure.getMessage());
                }
            }
        }
    }
}
