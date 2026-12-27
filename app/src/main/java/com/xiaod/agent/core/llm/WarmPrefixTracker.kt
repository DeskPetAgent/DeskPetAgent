package com.xiaod.agent.core.llm

import java.util.concurrent.ConcurrentHashMap

/**
 * 服务端前缀预热追踪（仅本次进程内存态，不做跨天持久化，避免隔天误判热前缀）。
 *
 * 读路径 [isWarmPrefix] 只读；只有请求真正成功后才由 [onPrefixRequestSucceeded] 标热。
 */
class WarmPrefixTracker {
    private val warmPrefixes = ConcurrentHashMap.newKeySet<String>()

    fun isWarmPrefix(prefixHash: String): Boolean =
        prefixHash.isNotBlank() && warmPrefixes.contains(prefixHash)

    fun onPrefixRequestSucceeded(prefixHash: String) {
        if (prefixHash.isNotBlank()) {
            warmPrefixes.add(prefixHash)
        }
    }
}
