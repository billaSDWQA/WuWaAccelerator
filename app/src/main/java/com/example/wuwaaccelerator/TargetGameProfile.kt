package com.example.wuwaaccelerator

/**
 * The only supported game target for the A55 build.
 *
 * Keep package lookup centralized so capture, foreground detection and
 * Game Mode control cannot silently select different regional builds.
 */
internal object TargetGameProfile {
    const val PACKAGE_NAME = "com.kurogame.wutheringwaves.samsung"
    const val DISPLAY_NAME = "鳴潮（Samsung Galaxy Store）"

    /**
     * Resolves the installed target UID. A missing package, lookup error or
     * invalid UID returns null. There is deliberately no Google Play fallback.
     */
    fun resolveUid(uidLookup: (String) -> Int?): Int? {
        return runCatching { uidLookup(PACKAGE_NAME) }
            .getOrNull()
            ?.takeIf { it > 0 }
    }
}
