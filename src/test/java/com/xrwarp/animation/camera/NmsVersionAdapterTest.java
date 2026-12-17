package com.xrwarp.animation.camera;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** P3-01：NMS 适配器版本能力探测必须覆盖兼容范围，并在不支持版本上关闭动画回退。 */
public final class NmsVersionAdapterTest {

    @Test
    void supportedVersionsMatchPaperFoliaCompatibilityRange() {
        assertTrue(NmsVersionAdapter.supportedVersion("1.20.6"));
        assertTrue(NmsVersionAdapter.supportedVersion("1.20.6-135-master"));
        assertTrue(NmsVersionAdapter.supportedVersion("1.21.11"));
        assertTrue(NmsVersionAdapter.supportedVersion("26.3"));
        assertTrue(NmsVersionAdapter.supportedVersion("26.4-53"));
        assertFalse(NmsVersionAdapter.supportedVersion("1.20.4"));
        assertFalse(NmsVersionAdapter.supportedVersion("1.8.8"));
        assertFalse(NmsVersionAdapter.supportedVersion("20.4"));
        assertFalse(NmsVersionAdapter.supportedVersion(""));
        assertFalse(NmsVersionAdapter.supportedVersion(null));
    }

    @Test
    void probeAllowsTestServerWithUnknownVersion() {
        NmsVersionAdapter.resetProbeCache();
        NmsVersionAdapter.Probe probe = NmsVersionAdapter.probe(null);
        assertTrue(probe.available());
        assertTrue(probe.reason().contains("兼容"));
    }
}
