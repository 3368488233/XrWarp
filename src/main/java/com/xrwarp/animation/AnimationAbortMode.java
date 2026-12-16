package com.xrwarp.animation;

/** 动画中止后的结算方式：回退直传同一落点，或按失败结算让调用方决定。 */
enum AnimationAbortMode {
    FALLBACK, FAIL
}
