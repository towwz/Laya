package com.music.laya.desktop

/**
 * Where this build comes from. Laya is by impin2rex (github.com/impin2rex/Laya, GPL-3.0); this
 * build is published from a fork of it, which is where updates are looked for. The original stays
 * credited in Settings.
 */
internal object DesktopProject {
    /** owner/name of the repository this build's releases are published from. */
    const val REPOSITORY = "towwz/Laya"
    const val URL = "https://github.com/$REPOSITORY"
    const val LATEST_RELEASE_API = "https://api.github.com/repos/$REPOSITORY/releases/latest"

    const val ORIGINAL_URL = "https://github.com/impin2rex/Laya"
}
