package com.tickforge.matching.event;

@FunctionalInterface
public interface EngineEventListener {
    /**
     * 在撮合单线程内回调：实现方必须只做非阻塞入队，严禁写 DB 或网络 I/O
     */
    void onEngineEvent(EngineEvent event);
}
