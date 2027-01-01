package com.music.bitchord.ui.lockscreen

/**
 * Whether the system's list of enabled accessibility services, `package/class`
 * entries joined by colons, names this one. The class may be written short.
 */
internal fun listsService(enabled: String, packageName: String, className: String): Boolean =
    enabled.split(':').any { entry ->
        val owner = entry.substringBefore('/')
        val name = entry.substringAfter('/', missingDelimiterValue = "")
        owner == packageName && (if (name.startsWith(".")) owner + name else name) == className
    }
