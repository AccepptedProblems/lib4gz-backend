package com.example.lib4gz.common.media

/** The name rule. The web app keeps the same rule in `src/app/shared/utils/attachment-limits.ts`. */
object FileNameRule {

    internal val PHOTO_ENDINGS = setOf("jpg", "jpeg", "png", "webp", "heic", "heif")

    internal val PROGRAM_PARTS = setOf(
        "exe", "com", "bat", "cmd", "msi", "scr", "pif", "cpl", "dll", "sys", "jar", "apk", "app",
        "dmg", "pkg", "deb", "rpm", "iso", "sh", "bash", "zsh", "ps1", "psm1", "vbs", "vbe", "js",
        "mjs", "jse", "wsf", "wsh", "hta", "lnk", "reg", "py", "pl", "rb", "php", "phtml", "asp",
        "aspx", "jsp", "cgi", "html", "htm", "xhtml", "svg", "xml", "swf",
    )

    fun passes(name: String?): Boolean {
        if (name == null) return false
        val base = name.substring(maxOf(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1)
        val parts = base.lowercase().split('.')
        if (parts.size < 2 || parts.first().isEmpty() || parts.last() !in PHOTO_ENDINGS) return false
        return parts.subList(1, parts.size - 1).none { it in PROGRAM_PARTS }
    }
}
