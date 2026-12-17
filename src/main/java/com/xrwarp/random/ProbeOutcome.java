package com.xrwarp.random;

/** 一次区块检查的结果：找到安全列返回 found，否则带回拒绝原因。 */
record ProbeOutcome(int x, int z, int groundY, SearchDiagnostics.Reason reason) {

    static ProbeOutcome none(SearchDiagnostics.Reason reason) {
        return new ProbeOutcome(-1, -1, -1, reason);
    }

    static ProbeOutcome found(int x, int z, int groundY) {
        return new ProbeOutcome(x, z, groundY, null);
    }

    boolean found() {
        return x >= 0;
    }
}
