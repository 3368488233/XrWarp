package probe;

import com.xrwarp.integration.TeleportSource;

/** 独立于 com.xrwarp 包的线程入口，用来验证当前线程栈分类不会把普通框架帧误判成 SELF。 */
public final class CurrentThreadProbe {
    private CurrentThreadProbe() {}

    public static TeleportSource classifyInFreshThread() throws Exception {
        ProbeThread thread = new ProbeThread();
        thread.start();
        thread.join(5000);
        if (thread.isAlive()) {
            throw new IllegalStateException("probe thread did not finish");
        }
        if (thread.failure != null) {
            throw thread.failure;
        }
        return thread.result;
    }

    private static final class ProbeThread extends Thread {
        private volatile TeleportSource result;
        private volatile RuntimeException failure;

        private ProbeThread() {
            super("xrwarp-stack-probe");
        }

        @Override
        public void run() {
            try {
                result = TeleportSource.classifyCurrentThread();
            } catch (Throwable t) {
                failure = new RuntimeException(t);
            }
        }
    }
}
