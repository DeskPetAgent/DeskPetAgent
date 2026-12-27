package com.xiaod.agent.core.cua

import com.xiaod.agent.core.model.ActionIdentity

/** 视觉兜底按需触发原因（`CuaVisionFallbackPolicy.TriggerReason` 的兼容别名）。 */
typealias VisionTriggerReason = CuaVisionFallbackPolicy.TriggerReason

/** 跨回合的轻量进度状态（只存包名 / 结构签名摘要与上一轮停滞标记，绝不含原始文本）。 */
data class VisionProgressState(
    val lastPackage: String = "",
    val lastTreeSignature: String = "",
    val lastTurnStalled: Boolean = false,
)

/**
 * 视觉兜底触发策略（纯 Kotlin）。
 *
 * 总开关默认关闭（[CuaVisionConfig.enabled] 默认 false）：只有 `config.usable == true`
 * 且页面非敏感、非系统权限弹窗、非 FLAG_SECURE 时，才可能返回触发原因；
 * 否则 100% 沿用阶段 A 纯无障碍树 + DeepSeek 文本路径。
 */
object CuaVisionFallbackPolicy {
    /** 视觉兜底按需触发原因。 */
    enum class TriggerReason(val wire: String) {
        /** 压缩后可用带文案交互节点过少（自绘 / Canvas / 视频画面等无障碍树稀疏页）。 */
        SPARSE_TREE("sparse_tree"),

        /** 连续两轮同包且压缩树结构签名未变，或上一轮无动作进展 / tap_text_not_found。 */
        STALLED_PROGRESS("stalled_progress"),

        /** 用户目标明确包含视觉定位线索词（图标 / 封面 / 叉号 / 右上角等）。 */
        VISUAL_INTENT("visual_intent"),

        /** 每步视觉直连：通过全部安全硬闸门后每回合都携带最新脱敏帧，跳过纯树先试错一轮。 */
        ALWAYS_DIRECT("always_direct"),
    }

    /** 带文案可交互节点少于此数视为稀疏树。 */
    const val SPARSE_TREE_MIN_LABELED_INTERACTIVE = 4

    /** 用户目标中的视觉定位线索词。 */
    val VISUAL_INTENT_KEYWORDS: List<String> = listOf(
        "图标", "图片", "封面", "画面", "广告", "叉号", "关闭按钮", "红色按钮",
        "左下角", "右下角", "右上角", "左上角", "中间", "看图",
    )

    /** 系统权限授权 / 安装器 / 安全中心 / SystemUI 弹窗包名：一律不截屏、不视觉兜底，直接交还真人。 */
    val SYSTEM_PERMISSION_PACKAGES: Set<String> = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.samsung.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.lbe.security.miui",
        "com.miui.packageinstaller",
        "com.miui.securitycenter",
        "com.android.systemui",
    )

    private val SYSTEM_PERMISSION_VENDOR_PREFIXES = listOf(
        "com.android.",
        "com.google.android.",
        "com.samsung.",
        "com.miui.",
        "com.lbe.",
        "com.coloros.",
        "com.oppo.",
        "com.oplus.",
        "com.realme.",
        "com.oneplus.",
        "com.vivo.",
        "com.huawei.",
        // R3 P3-07：荣耀新包名前缀（com.hihonor.permissioncontroller 等），仍受下方 permissioncontroller/packageinstaller 后缀限制。
        "com.hihonor.",
    )

    /** 统一系统权限/安全弹窗包名判定（精确集合优先，模糊子串仅限已知系统厂商前缀，避免普通第三方包名误命中停机，P3-22）。 */
    fun isSystemPermissionPackage(packageName: String): Boolean {
        val normalized = packageName.trim().lowercase()
        if (normalized.isEmpty()) return false
        if (normalized in SYSTEM_PERMISSION_PACKAGES) return true
        val fromSystemVendor = SYSTEM_PERMISSION_VENDOR_PREFIXES.any { normalized.startsWith(it) }
        return fromSystemVendor &&
            (normalized.contains("permissioncontroller") || normalized.contains("packageinstaller"))
    }

    /**
     * 是否应触发一次按需视觉兜底；返回 null 表示继续纯无障碍树文本路径。
     * `truncated == true` 时 fail-closed 拒绝截屏（树尾部可能丢失密码/验证码/收银台节点）。
     */
    fun shouldRequestVision(
        plan: AndroidSecureMask.MaskPlan,
        config: CuaVisionConfig,
        goal: String,
        progress: VisionProgressState = VisionProgressState(),
        truncated: Boolean = false,
    ): TriggerReason? {
        if (!config.usable) return null
        if (truncated) return null
        if (plan.requiresHumanTakeover || !plan.captureAllowed || plan.blackoutRequired) return null
        val screen = plan.maskedScreen
        if (screen.isSecureWindow) return null
        if (isSystemPermissionPackage(screen.normalizedPackage)) return null
        // 每步视觉直连：必须先过完上面全部安全硬闸门，再按用户显式选择的触发策略直连。
        if (config.triggerMode == CuaVisionTriggerMode.ALWAYS_VISION) return TriggerReason.ALWAYS_DIRECT
        if (hasVisualIntent(goal)) return VisionTriggerReason.VISUAL_INTENT
        if (isSparseTree(plan)) return VisionTriggerReason.SPARSE_TREE
        if (isStalledProgress(plan, progress)) return VisionTriggerReason.STALLED_PROGRESS
        return null
    }

    fun hasVisualIntent(goal: String): Boolean {
        if (goal.isBlank()) return false
        return VISUAL_INTENT_KEYWORDS.any { goal.contains(it) }
    }

    /** 压缩后可用带文案交互节点数：启用、可点/可编辑、非密码、非遮罩、且有非空 text/desc。 */
    fun countLabeledInteractiveNodes(plan: AndroidSecureMask.MaskPlan): Int {
        val screen = plan.maskedScreen
        return screen.nodes.count { node ->
            node.enabled &&
                (node.clickable || node.editable) &&
                !node.isPassword &&
                node.id !in plan.maskedNodeIds &&
                node.text != AndroidSecureMask.MASKED_SECRET &&
                node.contentDescription != AndroidSecureMask.MASKED_SECRET &&
                (node.text.isNotBlank() || node.contentDescription.isNotBlank())
        }
    }

    fun isSparseTree(plan: AndroidSecureMask.MaskPlan): Boolean {
        val screen = plan.maskedScreen
        if (screen.screenWidth <= 0 || screen.screenHeight <= 0) return false
        return countLabeledInteractiveNodes(plan) < SPARSE_TREE_MIN_LABELED_INTERACTIVE
    }

    /**
     * 压缩树结构签名：只对包名、屏幕尺寸与节点结构（id/viewId/class/bounds/可交互标记/脱敏 label 摘要）
     * 做 SHA-256 截断，不含原始文本，用于判断连续两轮页面结构是否变化。
     */
    fun treeStructureSignature(plan: AndroidSecureMask.MaskPlan): String {
        val screen = plan.maskedScreen
        val canonical = buildString {
            append(screen.normalizedPackage).append('|')
            append(screen.screenWidth).append('x').append(screen.screenHeight).append('|')
            screen.nodes.forEach { node ->
                append(node.id).append(',')
                append(node.viewId).append(',')
                append(node.className).append(',')
                append(node.bounds.left).append(',').append(node.bounds.top).append(',')
                append(node.bounds.right).append(',').append(node.bounds.bottom).append(',')
                append(if (node.clickable) '1' else '0')
                append(if (node.editable) '1' else '0')
                append(if (node.scrollable) '1' else '0')
                append(',')
                append(node.text.hashCode()).append(',')
                append(node.contentDescription.hashCode()).append(';')
            }
        }
        return ActionIdentity.sha256Hex(canonical).take(32)
    }

    fun isStalledProgress(plan: AndroidSecureMask.MaskPlan, progress: VisionProgressState): Boolean {
        val screen = plan.maskedScreen
        // lastTurnStalled 与树签名停滞均绑定同一前台包名，避免刚切到其它 App 时误判上一轮停滞。
        if (progress.lastPackage.isBlank() || progress.lastPackage != screen.normalizedPackage) return false
        if (progress.lastTurnStalled) return true
        if (progress.lastTreeSignature.isBlank()) return false
        return progress.lastTreeSignature == treeStructureSignature(plan)
    }

    /** 记录本轮结束后的进度状态，供下一轮判定 STALLED_PROGRESS。 */
    fun progressAfterTurn(
        plan: AndroidSecureMask.MaskPlan,
        turnStalled: Boolean = false,
    ): VisionProgressState = VisionProgressState(
        lastPackage = plan.maskedScreen.normalizedPackage,
        lastTreeSignature = treeStructureSignature(plan),
        lastTurnStalled = turnStalled,
    )
}

/**
 * 截屏硬节流：维护最近截屏单调时间戳，硬间隔 >= [MIN_INTERVAL_MS]（350ms，高于 AOSP 333ms 留 17ms 余量），
 * 尽量避免触发 Android `ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT = 3`；若仍收到系统限频码 3，
 * 由 [CuaIntervalShortBackoffPolicy] 决定退避 360ms 后有限重试一次，绝不无限重试或抛异常。
 */
class CuaVisionFrameThrottle(
    private val minIntervalMs: Long = MIN_INTERVAL_MS,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    private var lastCaptureElapsedMs: Long? = null

    @Synchronized
    fun tryAcquire(): Boolean {
        val now = clock()
        val last = lastCaptureElapsedMs
        if (last != null && now - last < minIntervalMs) return false
        lastCaptureElapsedMs = now
        return true
    }

    @Synchronized
    fun remainingCooldownMs(): Long {
        val last = lastCaptureElapsedMs ?: return 0L
        return (minIntervalMs - (clock() - last)).coerceAtLeast(0L)
    }

    @Synchronized
    fun reset() {
        lastCaptureElapsedMs = null
    }

    companion object {
        const val MIN_INTERVAL_MS = 350L
    }
}

/** 无障碍截屏系统限频（errorCode=3，interval_too_short）纯退避重试策略（纯 Kotlin，可 JVM 验证）。 */
object CuaIntervalShortBackoffPolicy {
    const val BACKOFF_MS = 360L
    const val MAX_RETRIES = 1

    /**
     * 给定已重试次数（首次收到限频时为 0），返回建议退避毫秒数；不再允许重试时返回 null。
     * 仅在原因为限频码对应的 `interval_too_short` 且重试次数未超 [MAX_RETRIES] 时放行。
     */
    fun nextBackoffDelayMs(reason: String, retryAttempt: Int): Long? {
        if (reason != "interval_too_short") return null
        if (retryAttempt < 0 || retryAttempt >= MAX_RETRIES) return null
        return BACKOFF_MS
    }
}

/**
 * 纯 Kotlin 灰度 8×8 dHash（64-bit）与汉明距离工具。
 *
 * 8×8 灰度网格每行做循环右邻比较（含末列与首列），共 8×8 = 64 bit；
 * 汉明距离 <= 2 可作为「画面未变」的参考判据；除计算进 `SanitizedVisionFrame.dHash` 外，
 * 阶段 C 通过 [shouldSkipStaticFrame]（伴看/持续观察去重）与高速流稳定等待轮询提供动态帧判定能力。
 */
object VisionFrameHash {
    const val GRID_SIZE = 8
    const val MAX_STATIC_HAMMING_DISTANCE = 2

    /** 将 ARGB 像素数组区域平均降采样到 8×8 灰度并计算 64-bit dHash（全 Long 算术防 32-bit 溢出）。 */
    fun computeDHash(argbPixels: IntArray, width: Int, height: Int): Long {
        require(width > 0 && height > 0) { "invalid_dimensions" }
        val totalPixels = width.toLong() * height.toLong()
        require(argbPixels.size.toLong() >= totalPixels) { "pixel_buffer_too_small" }
        val grid = Array(GRID_SIZE) { IntArray(GRID_SIZE) }
        val gridL = GRID_SIZE.toLong()
        val widthL = width.toLong()
        val heightL = height.toLong()
        for (row in 0 until GRID_SIZE) {
            val yStart = ((row.toLong() * heightL) / gridL).toInt()
            val yEnd = maxOf(yStart + 1, (((row + 1).toLong() * heightL) / gridL).toInt()).coerceAtMost(height)
            for (col in 0 until GRID_SIZE) {
                val xStart = ((col.toLong() * widthL) / gridL).toInt()
                val xEnd = maxOf(xStart + 1, (((col + 1).toLong() * widthL) / gridL).toInt()).coerceAtMost(width)
                var sum = 0L
                var count = 0
                for (y in yStart until yEnd) {
                    val offset = y * width
                    for (x in xStart until xEnd) {
                        val pixel = argbPixels[offset + x]
                        val r = (pixel shr 16) and 0xFF
                        val g = (pixel shr 8) and 0xFF
                        val b = pixel and 0xFF
                        sum += (r * 299 + g * 587 + b * 114) / 1000
                        count += 1
                    }
                }
                grid[row][col] = if (count > 0) (sum / count).toInt() else 0
            }
        }
        return fromGrayGrid(grid)
    }

    /** 直接由 8×8 灰度网格计算 64-bit dHash。 */
    fun fromGrayGrid(grid: Array<IntArray>): Long {
        require(grid.size == GRID_SIZE && grid.all { it.size == GRID_SIZE }) { "grid_must_be_8x8" }
        var hash = 0L
        var bit = 0
        for (row in 0 until GRID_SIZE) {
            for (col in 0 until GRID_SIZE) {
                val left = grid[row][col]
                val right = grid[row][(col + 1) % GRID_SIZE]
                if (left > right) hash = hash or (1L shl bit)
                bit += 1
            }
        }
        return hash
    }

    fun hammingDistance(a: Long, b: Long): Int = java.lang.Long.bitCount(a xor b)

    fun isStaticFrame(
        previousHash: Long?,
        currentHash: Long,
        hasNewExecutedAction: Boolean,
        maxHammingDistance: Int = MAX_STATIC_HAMMING_DISTANCE,
    ): Boolean = previousHash != null &&
        !hasNewExecutedAction &&
        hammingDistance(previousHash, currentHash) <= maxHammingDistance

    /**
     * 静态帧去重判定（纯函数，不丢首帧、不误跳新动作、不永久静默）：
     * - `prevHash == null`（首帧/尚未发送过）→ 不跳过（false）；
     * - `hasNewAction == true`（刚执行新动作）→ 不跳过（false）；
     * - `maxHoldMs <= 0` 或 `elapsedSinceLastSendMs` 不在 `[0, maxHoldMs)`（含负时钟偏移或已达最长静默上限）→ 不跳过（false）；
     * - 其余仅当汉明距离 <= [maxHammingDistance]（默认 [MAX_STATIC_HAMMING_DISTANCE]=2）时跳过（true）。
     */
    fun shouldSkipStaticFrame(
        prevHash: Long?,
        currHash: Long,
        hasNewAction: Boolean,
        elapsedSinceLastSendMs: Long,
        maxHoldMs: Long,
        maxHammingDistance: Int = MAX_STATIC_HAMMING_DISTANCE,
    ): Boolean {
        if (prevHash == null || hasNewAction) return false
        if (maxHoldMs <= 0L || elapsedSinceLastSendMs < 0L || elapsedSinceLastSendMs >= maxHoldMs) return false
        return hammingDistance(prevHash, currHash) <= maxHammingDistance
    }
}

/** 顶层同名便捷入口（参数名与任务书完全一致，供直接纯函数调用）。 */
fun shouldSkipStaticFrame(
    prevHash: Long?,
    currHash: Long,
    hasNewAction: Boolean,
    elapsedSinceLastSendMs: Long,
    maxHoldMs: Long,
): Boolean = VisionFrameHash.shouldSkipStaticFrame(
    prevHash = prevHash,
    currHash = currHash,
    hasNewAction = hasNewAction,
    elapsedSinceLastSendMs = elapsedSinceLastSendMs,
    maxHoldMs = maxHoldMs,
)
